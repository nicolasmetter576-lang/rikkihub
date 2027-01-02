package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.EmbeddingGenerationParams
import me.rerere.ai.provider.EmbeddingGenerationResult
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ContextCheckpointKind
import me.rerere.ai.ui.ContextCheckpointMetadata
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.isContextLengthError
import me.rerere.rikkihub.data.ai.prompts.IN_TURN_CONTINUATION_FOCUS
import me.rerere.rikkihub.data.ai.prompts.IN_TURN_CONTINUATION_INSTRUCTION
import me.rerere.rikkihub.data.ai.prompts.buildChunkFinalPrompt
import me.rerere.rikkihub.data.ai.prompts.buildChunkStagePrompt
import me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot
import me.rerere.rikkihub.data.ai.tools.applyBuiltinOverrides
import me.rerere.rikkihub.data.ai.tools.local.PseudoIoNames
import me.rerere.rikkihub.data.ai.tools.local.buildPseudoIoTools
import me.rerere.rikkihub.data.cli.CliContentSafetyException
import me.rerere.rikkihub.data.cli.CliContextBudgetException
import me.rerere.rikkihub.data.cli.CliOutputTruncatedException
import me.rerere.rikkihub.data.cli.CliStepLimitException
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.insertContextCheckpoint
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.data.model.withEntryEnabled
import me.rerere.rikkihub.data.ai.tavern.PreparedTurn
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.ai.tavern.TurnPreparation
import me.rerere.rikkihub.data.ai.tavern.TurnRequest
import me.rerere.rikkihub.service.OverflowFailureContext
import me.rerere.rikkihub.service.OverflowRetryPlan
import me.rerere.rikkihub.service.OverflowRetryStage
import me.rerere.rikkihub.service.buildInTurnCheckpoint
import me.rerere.rikkihub.service.compressionCommitError
import me.rerere.rikkihub.service.hasOverflowExecutionResult
import me.rerere.rikkihub.service.planOverflowRetry
import me.rerere.rikkihub.service.serializeForChunkedCompression
import me.rerere.tavern.prompt.PromptMarkers
import me.rerere.rikkihub.utils.JsonInstant
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

/**
 * 压缩摘要（移植上游 7cceda2 的 CompressionSummaryTest，另加请求前缀一致的用例）：
 * 摘要请求与正常对话用同一套组装，只在末尾多一条指令，才能命中提示词缓存。
 */
class CompressionSummaryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun reply(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())

    @Test
    fun `plain text reply is the summary`() {
        val summary = reply(UIMessagePart.Text("  [Summary of previous conversation]\n## User Goals\n...  "))
            .compressionSummaryOrNull()
        assertEquals("[Summary of previous conversation]\n## User Goals\n...", summary)
    }

    @Test
    fun `reply with a tool call is rejected even if it has text`() {
        val summary = reply(
            UIMessagePart.Text("Let me check the file first."),
            UIMessagePart.Tool(toolCallId = "call_1", toolName = "workspace_shell", input = "{}"),
        ).compressionSummaryOrNull()
        assertNull(summary)
    }

    @Test
    fun `inline think tags and reasoning parts are not part of the summary`() {
        assertEquals(
            "[Summary of previous conversation]",
            reply(UIMessagePart.Text("<think>planning</think>\n[Summary of previous conversation]")).compressionSummaryOrNull(),
        )
        assertEquals(
            "[Summary]",
            reply(UIMessagePart.Reasoning(reasoning = "planning"), UIMessagePart.Text("[Summary]")).compressionSummaryOrNull(),
        )
        assertEquals("", reply().compressionSummaryOrNull())
    }

    private fun textResult(message: UIMessage) = TextGenerationResult(
        id = "r", model = "scripted-chat", message = message, finishReason = "stop",
    )

    @Test
    fun `summary request is the chat request plus one instruction, without the output cap`() = runBlocking {
        val model = testChatModel()
        val settings = testSettings(model)
        val assistant = testAssistant().copy(promptPreset = AssistantPresets.withSystemPrompt("You are helpful."), maxTokens = 256)
        val history = listOf(UIMessage.user("hello"), UIMessage.assistant("hi there"))
        val tool = echoTool()

        // 正常对话的一步：记下发给 provider 的消息
        val chatProvider = ScriptedProvider(ArrayDeque(listOf(textStepScript("ok"))))
        testGenerationLoop(chatProvider, FakeContext(tempFolder.newFolder())).generateText(
            settings = settings, model = model, messages = history, assistant = assistant, tools = listOf(tool),
            conversationId = kotlin.uuid.Uuid.random(),
        ).toList()
        val chatRequest = chatProvider.streamMessages.single()

        val summaryProvider = ScriptedProvider(
            attempts = ArrayDeque(),
            results = ArrayDeque(listOf(textResult(UIMessage.assistant("[Summary]")))),
        )
        val conversationId = kotlin.uuid.Uuid.random()
        val result = testGenerationLoop(summaryProvider, FakeContext(tempFolder.newFolder())).generateCompressionSummary(
            settings = settings,
            model = model,
            messages = history,
            inputTransformers = emptyList(),
            assistant = assistant,
            memories = emptyList(),
            toolSnapshotProvider = { fixedToolsSnapshot(listOf(tool)) },
            compressPrompt = "SUMMARIZE",
            conversationSystemPrompt = null,
            turn = null,
            conversationId = conversationId,
        )
        assertEquals("[Summary]", result.summary)
        assertEquals(1, result.requestCount)
        assertFalse(result.chunked)
        val params = summaryProvider.generateParams.single()
        assertNull("the summary must not be cut off by the chat reply cap", params.maxTokens)
        assertEquals(listOf(tool.name), params.tools.map { it.name })
        assertEquals(conversationId.toString(), params.sessionId)
        val sent = summaryProvider.generateMessages.single()
        // 同样的系统提示词和历史，末尾多一条指令
        assertEquals(chatRequest.map { it.role to it.toText() }, sent.dropLast(1).map { it.role to it.toText() })
        assertEquals(MessageRole.USER to "SUMMARIZE", sent.last().role to sent.last().toText())
    }

    @Test
    fun `a summary request answered with a tool call fails instead of saving`() {
        val model = testChatModel()
        val provider = ScriptedProvider(
            attempts = ArrayDeque(),
            results = ArrayDeque(
                listOf(textResult(reply(UIMessagePart.Tool(toolCallId = "c", toolName = "echo_tool", input = "{}")))
                    .copy(finishReason = "MAX_TOKENS"))
            ),
        )
        assertThrows(CompressionToolCallException::class.java) {
            runBlocking {
                testGenerationLoop(provider, FakeContext(tempFolder.newFolder())).generateCompressionSummary(
                    settings = testSettings(model),
                    model = model,
                    messages = listOf(UIMessage.user("hello")),
                    inputTransformers = emptyList(),
                    assistant = testAssistant(),
                    memories = emptyList(),
                    toolSnapshotProvider = { fixedToolsSnapshot(listOf(echoTool())) },
                    compressPrompt = "SUMMARIZE",
                    conversationSystemPrompt = null,
                    turn = null,
                    conversationId = kotlin.uuid.Uuid.random(),
                )
            }
        }
    }

    /** 伪工具读写开着时历史全是 write 调用，模型照样用 write 交摘要（常常并行带一个 read）。 */
    @Test
    fun `with pseudo io a summary written through write is the summary`() {
        val model = testChatModel()
        val names = PseudoIoNames(read = "read", write = "write")
        val tools = buildPseudoIoTools().applyBuiltinOverrides(emptyMap())
        fun summarize(reply: UIMessage) = runBlocking {
            val provider = ScriptedProvider(attempts = ArrayDeque(), results = ArrayDeque(listOf(textResult(reply))))
            testGenerationLoop(provider, FakeContext(tempFolder.newFolder())).generateCompressionSummary(
                settings = testSettings(model),
                model = model,
                messages = listOf(UIMessage.user("hello")),
                inputTransformers = emptyList(),
                assistant = testAssistant(),
                memories = emptyList(),
                toolSnapshotProvider = { ChatToolSnapshot(tools = tools, bindings = tools.associateBy { it.name }, pseudoIo = names) },
                compressPrompt = "SUMMARIZE",
                conversationSystemPrompt = null,
                turn = null,
                conversationId = kotlin.uuid.Uuid.random(),
            )
        }
        val write = UIMessagePart.Tool(toolCallId = "w", toolName = "write", input = """{"content":"[Summary]"}""")
        val read = UIMessagePart.Tool(toolCallId = "r", toolName = "read", input = "{}")
        assertEquals("[Summary]", summarize(reply(write)).summary)
        assertEquals("[Summary]", summarize(reply(write, read)).summary)
        // write 没带内容、或者调了别的工具，仍然算失败
        assertThrows(CompressionToolCallException::class.java) {
            summarize(reply(UIMessagePart.Tool(toolCallId = "w", toolName = "write", input = "{}")))
        }
        assertThrows(CompressionToolCallException::class.java) {
            summarize(reply(write, UIMessagePart.Tool(toolCallId = "e", toolName = "echo_tool", input = "{}")))
        }
    }

    @Test
    fun `requests after a checkpoint start from the summary`() = runBlocking {
        val model = testChatModel()
        val provider = ScriptedProvider(ArrayDeque(listOf(textStepScript("ok"))))
        val checkpoint = UIMessage.user("[Summary]").copy(isContextCheckpoint = true)
        testGenerationLoop(provider, FakeContext(tempFolder.newFolder())).generateText(
            settings = testSettings(model),
            model = model,
            messages = listOf(UIMessage.user("old"), UIMessage.assistant("old reply"), checkpoint, UIMessage.user("new")),
            assistant = testAssistant(),
        ).toList()
        val sent = provider.streamMessages.single().filter { it.role != MessageRole.SYSTEM }
        assertEquals(listOf("[Summary]", "new"), sent.map { it.toText() })
        assertTrue(sent.first().isContextCheckpoint)
    }

    @Test
    fun `a tool turn that overflows can continue with only its new checkpoint as chat history`() = runBlocking {
        val model = testChatModel()
        val settings = testSettings(model)
        val assistant = testAssistant().copy(tavernMode = true, promptPreset = AssistantPresets.withSystemPrompt("System"))
        val task = UIMessage.user("Finish the draft").toMessageNode()
        var conversation = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(task))
        val provider = ScriptedProvider(
            attempts = ArrayDeque(listOf(
                toolStepScript("call", "echo_tool"),
                ScriptedAttempt(emptyList(), HttpException("maximum context length exceeded", 400)),
                textStepScript("I continued the draft."),
            )),
            results = ArrayDeque(listOf(textResult(UIMessage.assistant("The tool completed. The draft still needs a conclusion.")))),
        )
        val loop = testGenerationLoop(provider, FakeContext(tempFolder.newFolder()))
        val runtime = TavernRuntime()
        try {
            val turn = prepareTavernTurn(runtime, assistant, model, settings, conversation)
            var failedRequestEnd: UIMessage? = null
            val overflow = runCatching {
                loop.generateTextObserved(
                    settings = settings, model = model, messages = conversation.currentMessages, assistant = assistant,
                    tools = listOf(echoTool()), turn = turn,
                    requestObserver = ProviderRequestObserver { _, _, _, history -> failedRequestEnd = history.last() },
                ).buffer(0).collect { chunk ->
                    if (chunk is GenerationChunk.Messages) conversation = conversation.updateCurrentMessages(chunk.messages)
                }
            }.exceptionOrNull()
            assertTrue(overflow?.isContextLengthError() == true)
            val end = conversation.messageNodes.last()
            assertEquals(end.currentMessage.id, failedRequestEnd?.id)
            assertTrue(end.currentMessage.getTools().single().hasOverflowExecutionResult(allowLegacyResult = false))

            val failure = OverflowFailureContext(
                task.currentMessage.id, end.id, end.currentMessage.id,
                isHistoricalRegenerate = false, midTurnAfterToolExecution = true, frozenTurn = turn,
            )
            val plan = planOverflowRetry(conversation, failure, chatBudget = null, forceInTurn = false) as OverflowRetryPlan.Ready
            assertEquals(OverflowRetryStage.IN_TURN_CONTINUATION, plan.stage)
            val request = plan.toCompressRequest()
            val summary = loop.generateStandaloneCompressionSummary(
                settings = settings, model = model, assistant = assistant, conversationId = conversation.id,
                materials = serializeForChunkedCompression(conversation.messageNodes), initialPreviousSummary = "",
                inputBudgetTokens = 4_000, summaryTokens = 120, maxRequests = 3, timeoutSeconds = null,
                renderStage = { prev, seg, target -> buildChunkStagePrompt(prev, seg, IN_TURN_CONTINUATION_FOCUS, target, "English") },
                renderFinal = { prev, seg, target -> buildChunkFinalPrompt("## Progress", prev, seg, IN_TURN_CONTINUATION_FOCUS, target, "English") },
            )
            val summaryRequest = provider.generateMessages.single().single().toText()
            assertTrue(summaryRequest.contains("Finish the draft"))
            assertTrue(summaryRequest.contains("echo_tool"))
            assertTrue(summaryRequest.contains(IN_TURN_CONTINUATION_FOCUS))
            val (body, originals) = buildInTurnCheckpoint(summary.summary, emptyList(), request, 4_000)
            assertEquals(1, originals)
            assertTrue(body.endsWith(IN_TURN_CONTINUATION_INSTRUCTION))
            assertNull(compressionCommitError(conversation, conversation, null, requireTailAnchor = request.requireTailAnchor))

            val compressed = checkNotNull(conversation.insertContextCheckpoint(
                end.id, body, ContextCheckpointMetadata(
                    kind = ContextCheckpointKind.OVERFLOW_RETRY, inTurnContinuation = true,
                    anchorUserMessageId = request.anchorUserMessageId.toString(),
                ),
            ))
            val checkpoint = compressed.currentMessages.last()
            assertEquals(conversation.messageNodes, compressed.messageNodes.dropLast(1))
            val resumed = loop.generateText(
                settings = settings, model = model, messages = compressed.currentMessages,
                assistant = assistant, turn = failure.frozenTurn, tools = listOf(echoTool()),
            ).toList().filterIsInstance<GenerationChunk.Messages>().last().messages
            assertEquals(listOf(checkpoint), provider.streamMessages.last().filterNot { it.isSynthetic })
            assertEquals(compressed.currentMessages, resumed.dropLast(1))
            assertEquals("I continued the draft.", resumed.last().toText())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `a tavern preset that drops the tail checkpoint fails before the provider is called`() {
        val model = testChatModel()
        val settings = testSettings(model)
        val assistant = testAssistant().copy(
            tavernMode = true,
            promptPreset = AssistantPresets.withSystemPrompt("System").withEntryEnabled(PromptMarkers.CHAT_HISTORY, false),
        )
        val checkpoint = UIMessage.user("Continue from this checkpoint").copy(isContextCheckpoint = true)
        val conversation = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(checkpoint.toMessageNode()))
        val provider = ScriptedProvider(ArrayDeque(listOf(textStepScript("Unexpected reply"))))
        val runtime = TavernRuntime()
        try {
            val error = assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    testGenerationLoop(provider, FakeContext(tempFolder.newFolder())).generateText(
                        settings = settings, model = model, messages = conversation.currentMessages, assistant = assistant,
                        turn = prepareTavernTurn(runtime, assistant, model, settings, conversation),
                    ).toList()
                }
            }
            assertTrue(error.message.orEmpty().contains("Tavern prompt assembly dropped the context checkpoint"))
            assertTrue(provider.streamMessages.isEmpty())
        } finally {
            runtime.close()
        }
    }

    private suspend fun prepareTavernTurn(
        runtime: TavernRuntime,
        assistant: Assistant,
        model: Model,
        settings: Settings,
        conversation: Conversation,
    ): PreparedTurn = TurnPreparation(runtime).prepare(TurnRequest(
        assistant = assistant, model = model, settings = settings,
        conversationId = conversation.id, metadata = conversation.tavernMetadata,
        conversationLibraryEntryIds = conversation.modeInjectionIds, conversationLorebookIds = conversation.lorebookIds,
        customSystemPrompt = conversation.customSystemPrompt, messages = conversation.currentMessages,
        userName = "Writer", charName = "Assistant",
    ))

    private class HandlerProvider(
        private val onGenerate: suspend (Int, List<UIMessage>, TextGenerationParams) -> TextGenerationResult,
    ) : Provider<ProviderSetting> {
        val prompts = mutableListOf<String>()
        val paramsList = mutableListOf<TextGenerationParams>()
        override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()
        override suspend fun generateText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): TextGenerationResult {
            prompts += messages.single().toText()
            paramsList += params
            return onGenerate(prompts.size, messages, params)
        }
        override suspend fun streamText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<StreamChunk> = flow {}
        override suspend fun generateEmbedding(
            providerSetting: ProviderSetting,
            params: EmbeddingGenerationParams,
        ): EmbeddingGenerationResult = error("unused")
    }

    private fun standaloneLoop(
        provider: Provider<ProviderSetting>,
        dao: UsageTestDAO? = null,
        scope: CoroutineScope? = null,
    ): GenerationLoop {
        val fakeCtx = FakeContext(tempFolder.newFolder())
        val pm = ProviderManager(OkHttpClient(), fakeCtx.cacheDir, fakeCtx.filesDir).apply { registerProvider("openai", provider) }
        val recorder = if (dao != null && scope != null) UsageRecorder(dao, scope) else null
        return GenerationLoop(context = fakeCtx, providerManager = pm, json = JsonInstant, usageRecorder = recorder)
    }

    @Test
    fun `standalone chunked compression hands running summary across stages and records compression usage`() = runBlocking<Unit> {
        val model = testChatModel()
        val dao = UsageTestDAO()
        val usageScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val provider = HandlerProvider { call, msgs, _ ->
            val prompt = msgs.single().toText()
            val text = if (prompt.startsWith("Write an updated running summary")) {
                "STAGE_$call"
            } else {
                "[Summary of previous conversation]\nFINAL"
            }
            TextGenerationResult(
                id = "r$call",
                model = "scripted-chat",
                message = UIMessage.assistant(text),
                finishReason = "stop",
                usage = TokenUsage(promptTokens = 100 * call, completionTokens = 20 * call, totalTokens = 120 * call),
            )
        }
        val progress = mutableListOf<Triple<Int, Int, Int>>()
        try {
            val materials = (1..6).map { "[Message #$it | User]\n" + "alpha beta gamma delta ".repeat(15) + "end$it" }
            val result = standaloneLoop(provider, dao, usageScope).generateStandaloneCompressionSummary(
                settings = testSettings(model),
                model = model,
                assistant = testAssistant(),
                conversationId = Uuid.random(),
                materials = materials,
                initialPreviousSummary = "",
                inputBudgetTokens = 360,
                summaryTokens = 80,
                maxRequests = 8,
                timeoutSeconds = null,
                renderStage = { prev, seg, t -> buildChunkStagePrompt(prev, seg, "", t, "English") },
                renderFinal = { prev, seg, t -> buildChunkFinalPrompt("## Result", prev, seg, "", t, "English") },
                onProgress = { c, total, req -> progress += Triple(c, total, req) },
            )
            assertTrue(result.chunked)
            assertTrue("expected >=2 calls, got ${result.requestCount}", result.requestCount >= 2)
            assertTrue(result.summary.startsWith("[Summary of previous conversation]"))
            assertTrue("STAGE_1" in provider.prompts[1])
            assertTrue(progress.isNotEmpty())
            assertEquals(result.requestCount, dao.records.size)
            assertTrue(dao.records.all { it.source == UsageSource.COMPRESSION.name })
            assertEquals(provider.prompts.indices.sumOf { (it + 1) * 120 }, result.totalUsage?.totalTokens)
            assertTrue(provider.paramsList.all { it.tools.isEmpty() && it.maxTokens == null })
        } finally {
            usageScope.cancel()
        }
    }

    @Test
    fun `standalone compression shrinks budget on context length error and enforces maxRequests`() = runBlocking<Unit> {
        val model = testChatModel()
        var firstFailure = true
        val provider = HandlerProvider { call, _, _ ->
            if (firstFailure) {
                firstFailure = false
                throw IllegalStateException("This model's maximum context length is 200 tokens (context_length_exceeded)")
            }
            TextGenerationResult(
                id = "r$call",
                model = "scripted-chat",
                message = UIMessage.assistant("Summary step $call"),
                finishReason = "stop",
                usage = TokenUsage(promptTokens = 50, completionTokens = 10, totalTokens = 60),
            )
        }
        val materials = (1..4).map { "[Message #$it | User]\n" + "alpha beta gamma delta ".repeat(40) + "m$it" }
        val shrunkResult = standaloneLoop(provider).generateStandaloneCompressionSummary(
            settings = testSettings(model),
            model = model,
            assistant = testAssistant(),
            conversationId = Uuid.random(),
            materials = materials,
            initialPreviousSummary = "",
            inputBudgetTokens = 900,
            summaryTokens = 80,
            maxRequests = 8,
            timeoutSeconds = null,
            renderStage = { prev, seg, t -> buildChunkStagePrompt(prev, seg, "", t, "English") },
            renderFinal = { prev, seg, t -> buildChunkFinalPrompt("## Result", prev, seg, "", t, "English") },
        )
        assertTrue(shrunkResult.chunked)
        assertTrue(shrunkResult.requestCount >= 2)

        assertThrows(CompressionRequestLimitException::class.java) {
            runBlocking {
                val failProvider = HandlerProvider { call, _, _ ->
                    TextGenerationResult(id = "r$call", model = "scripted-chat", message = UIMessage.assistant("S$call"))
                }
                standaloneLoop(failProvider).generateStandaloneCompressionSummary(
                    settings = testSettings(model),
                    model = model,
                    assistant = testAssistant(),
                    conversationId = Uuid.random(),
                    materials = materials,
                    initialPreviousSummary = "",
                    inputBudgetTokens = 400,
                    summaryTokens = 80,
                    maxRequests = 1,
                    timeoutSeconds = null,
                    renderStage = { prev, seg, t -> buildChunkStagePrompt(prev, seg, "", t, "English") },
                    renderFinal = { prev, seg, t -> buildChunkFinalPrompt("## Result", prev, seg, "", t, "English") },
                )
            }
        }
    }

    @Test
    fun `request timeout throws CompressionTimeoutException while external cancellation stays CancellationException`() {
        val model = testChatModel()
        val slowProvider = HandlerProvider { _, _, _ ->
            delay(2_500)
            TextGenerationResult(id = "late", model = "scripted-chat", message = UIMessage.assistant("late"))
        }
        assertThrows(CompressionTimeoutException::class.java) {
            runBlocking {
                standaloneLoop(slowProvider).generateStandaloneCompressionSummary(
                    settings = testSettings(model),
                    model = model,
                    assistant = testAssistant(),
                    conversationId = Uuid.random(),
                    materials = listOf("[Message #1 | User]\nhi"),
                    initialPreviousSummary = "",
                    inputBudgetTokens = 1_000,
                    summaryTokens = 100,
                    maxRequests = 4,
                    timeoutSeconds = 1,
                    renderStage = { prev, seg, t -> buildChunkStagePrompt(prev, seg, "", t, "English") },
                    renderFinal = { prev, seg, t -> buildChunkFinalPrompt("## Result", prev, seg, "", t, "English") },
                )
            }
        }

        // External coroutine cancellation must propagate CancellationException, never misclassify as timeout
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val waitingProvider = HandlerProvider { _, _, _ ->
                entered.complete(Unit)
                delay(10_000)
                TextGenerationResult(id = "never", model = "scripted-chat", message = UIMessage.assistant("never"))
            }
            var caught: Throwable? = null
            val job = launch {
                try {
                    standaloneLoop(waitingProvider).generateStandaloneCompressionSummary(
                        settings = testSettings(model),
                        model = model,
                        assistant = testAssistant(),
                        conversationId = Uuid.random(),
                        materials = listOf("[Message #1 | User]\nhi"),
                        initialPreviousSummary = "",
                        inputBudgetTokens = 1_000,
                        summaryTokens = 100,
                        maxRequests = 4,
                        timeoutSeconds = 30,
                        renderStage = { prev, seg, t -> buildChunkStagePrompt(prev, seg, "", t, "English") },
                        renderFinal = { prev, seg, t -> buildChunkFinalPrompt("## Result", prev, seg, "", t, "English") },
                    )
                } catch (t: Throwable) {
                    caught = t
                }
            }
            entered.await()
            job.cancel()
            job.join()
            assertTrue("expected CancellationException, got $caught", caught is CancellationException)
        }
    }

    @Test
    fun `single request compression rejects a partial summary ending with length`() {
        assertSingleSummaryRejected("length")
    }

    @Test
    fun `single request compression rejects a partial summary ending with MAX_TOKENS`() {
        assertSingleSummaryRejected("MAX_TOKENS")
    }

    @Test
    fun `single request compression rejects an incomplete summary at the output limit`() {
        assertSingleSummaryRejected("incomplete:max_output_tokens")
    }

    @Test
    fun `single request compression rejects a summary cut short by content filtering`() {
        assertSingleSummaryRejected("content_filter")
    }

    @Test
    fun `single request compression rejects refusal failed and requires action without tool calls`() {
        for (reason in listOf("refusal", "failed", "requires_action")) assertSingleSummaryRejected(reason)
    }

    @Test
    fun `a reasoning-only response at the output limit reports truncation before empty summary`() {
        assertSingleSummaryRejected("MAX_TOKENS", reply(UIMessagePart.Reasoning(reasoning = "planning")))
    }

    @Test
    fun `compression permits normal missing and unknown finish reasons`() {
        val model = testChatModel()
        for (reason in listOf("stop", "end_turn", "completed", "gateway_finished", null)) {
            validateCompressionFinishReason(reason)
            val provider = ScriptedProvider(ArrayDeque(), ArrayDeque(listOf(
                textResult(UIMessage.assistant("Summary")).copy(finishReason = reason),
            )))
            val result = runBlocking { generateSingleSummary(model, provider) }
            assertEquals("Summary", result.summary)
        }
    }

    @Test
    fun `compression classifies every explicit non-success lifecycle finish reason`() {
        for (reason in listOf("FAILED", "cancelled", "aborted", "in_progress", "queued", "requires_action")) {
            val error = assertThrows(reason, CompressionSummaryTruncatedException::class.java) {
                validateCompressionFinishReason(reason)
            }
            assertEquals(MessageStopReason.INCOMPLETE, error.stopReason)
            assertEquals(reason, error.rawFinishReason)
        }
        assertEquals(MessageStopReason.STEP_LIMIT,
            assertThrows(CompressionSummaryTruncatedException::class.java) {
                validateCompressionFinishReason("max_turn_requests")
            }.stopReason)
    }

    @Test
    fun `chunked compression rejects a partial running summary before the next stage`() {
        for (reason in rejectedReasons) assertChunkedSummaryRejected(atFinalStage = false, reason)
    }

    @Test
    fun `chunked compression rejects a partial final summary`() {
        for (reason in rejectedReasons) assertChunkedSummaryRejected(atFinalStage = true, reason)
    }

    @Test
    fun `an abnormal finish reason resembling input overflow does not shrink and retry the segment`() {
        val error = assertChunkedSummaryRejected(atFinalStage = false, "incomplete:maximum context length")
        assertTrue(error.isContextLengthError())
        assertEquals(MessageStopReason.INCOMPLETE, error.stopReason)
    }

    @Test
    fun `compressionReply maps AGY safety output and step exceptions without context-length chunk retry`() = runBlocking {
        val model = testChatModel()
        val cases = listOf(
            Triple(CliContentSafetyException(), MessageStopReason.CONTENT_FILTER, "content_filter"),
            Triple(CliOutputTruncatedException(), MessageStopReason.MAX_TOKENS, "max_tokens"),
            Triple(CliStepLimitException(), MessageStopReason.STEP_LIMIT, "max_turn_requests"),
        )
        for ((err, expectedReason, expectedRaw) in cases) {
            var calls = 0
            val provider = HandlerProvider { _, _, _ ->
                calls++
                throw err
            }
            val caught = assertThrows(expectedRaw, CompressionSummaryTruncatedException::class.java) {
                runBlocking {
                    standaloneLoop(provider).generateStandaloneCompressionSummary(
                        settings = testSettings(model),
                        model = model,
                        assistant = testAssistant(),
                        conversationId = Uuid.random(),
                        materials = (1..4).map { "Chunk $it " + "alpha beta ".repeat(20) },
                        initialPreviousSummary = "",
                        inputBudgetTokens = 400,
                        summaryTokens = 80,
                        maxRequests = 6,
                        timeoutSeconds = null,
                        renderStage = { prev, seg, t -> buildChunkStagePrompt(prev, seg, "", t, "English") },
                        renderFinal = { prev, seg, t -> buildChunkFinalPrompt("## Result", prev, seg, "", t, "English") },
                    )
                }
            }
            assertEquals(expectedReason, caught.stopReason)
            assertEquals(expectedRaw, caught.rawFinishReason)
            assertEquals("Must not shrink/retry on $expectedRaw", 1, calls)
        }

        // CliContextBudgetException passes through without turning into CompressionSummaryTruncatedException.
        val budgetProvider = object : Provider<ProviderSetting> by ScriptedProvider(ArrayDeque()) {
            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): TextGenerationResult = throw CliContextBudgetException()
        }
        val budgetErr = runCatching {
            testGenerationLoop(budgetProvider, FakeContext(tempFolder.newFolder())).generateCompressionSummary(
                settings = testSettings(model),
                model = model,
                messages = listOf(UIMessage.user("hi")),
                inputTransformers = emptyList(),
                assistant = testAssistant(),
                memories = emptyList(),
                toolSnapshotProvider = { fixedToolsSnapshot(emptyList()) },
                compressPrompt = "SUMMARIZE",
                conversationSystemPrompt = null,
                turn = null,
                conversationId = Uuid.random(),
            )
        }.exceptionOrNull()
        assertTrue("Expected CliContextBudgetException, got $budgetErr", budgetErr is CliContextBudgetException)
    }

    private val rejectedReasons = listOf(
        "length", "MAX_TOKENS", "incomplete:max_output_tokens", "content_filter", "refusal", "failed", "requires_action",
    )

    private fun assertSingleSummaryRejected(
        finishReason: String,
        message: UIMessage = UIMessage.assistant("[Summary]\nPartial text"),
    ) {
        val model = testChatModel()
        val partial = textResult(message).copy(finishReason = finishReason)
        val provider = ScriptedProvider(
            attempts = ArrayDeque(),
            results = ArrayDeque(listOf(partial)),
        )

        val error = assertThrows("A summary ending with $finishReason must be rejected", CompressionSummaryTruncatedException::class.java) {
            runBlocking { generateSingleSummary(model, provider) }
        }
        val expected = when (finishReason) {
            "length", "MAX_TOKENS", "incomplete:max_output_tokens" -> MessageStopReason.MAX_TOKENS
            "content_filter", "refusal" -> MessageStopReason.CONTENT_FILTER
            else -> MessageStopReason.INCOMPLETE
        }
        assertEquals(expected, error.stopReason)
        assertEquals(finishReason, error.rawFinishReason)
        assertEquals(1, provider.generateCalls)
    }

    private suspend fun generateSingleSummary(model: Model, provider: ScriptedProvider) =
        testGenerationLoop(provider, FakeContext(tempFolder.newFolder())).generateCompressionSummary(
            settings = testSettings(model),
            model = model,
            messages = listOf(UIMessage.user("hello"), UIMessage.assistant("hi there")),
            inputTransformers = emptyList(),
            assistant = testAssistant(),
            memories = emptyList(),
            toolSnapshotProvider = { fixedToolsSnapshot(emptyList()) },
            compressPrompt = "SUMMARIZE",
            conversationSystemPrompt = null,
            turn = null,
            conversationId = Uuid.random(),
        )

    private fun assertChunkedSummaryRejected(atFinalStage: Boolean, reason: String): CompressionSummaryTruncatedException {
        val model = testChatModel()
        var truncatedCall: Int? = null
        val provider = HandlerProvider { call, messages, _ ->
            val isFinal = messages.single().toText().startsWith("Write the final structured summary")
            val hitOutputLimit = if (atFinalStage) isFinal && call > 1 else call == 1 && !isFinal
            if (hitOutputLimit) truncatedCall = call
            textResult(UIMessage.assistant(if (hitOutputLimit) "Partial summary" else "STAGE_$call"))
                .copy(finishReason = if (hitOutputLimit) reason else if (call == 1) null else "gateway_finished")
        }

        val error = assertThrows(reason, CompressionSummaryTruncatedException::class.java) {
            runBlocking {
                standaloneLoop(provider).generateStandaloneCompressionSummary(
                    settings = testSettings(model),
                    model = model,
                    assistant = testAssistant(),
                    conversationId = Uuid.random(),
                    materials = (1..6).map { "Message $it\n" + "alpha beta gamma delta ".repeat(15) + "end$it" },
                    initialPreviousSummary = "",
                    inputBudgetTokens = 360,
                    summaryTokens = 80,
                    maxRequests = 8,
                    timeoutSeconds = null,
                    renderStage = { prev, seg, t -> buildChunkStagePrompt(prev, seg, "", t, "English") },
                    renderFinal = { prev, seg, t -> buildChunkFinalPrompt("## Result", prev, seg, "", t, "English") },
                )
            }
        }
        assertEquals(reason, error.rawFinishReason)
        assertEquals("Compression must stop on the stage that returned $reason", truncatedCall, provider.prompts.size)
        return error
    }
}

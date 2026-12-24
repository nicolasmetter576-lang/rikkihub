package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.IMAGE_GENERATION_FAILED_FINISH_REASON
import me.rerere.ai.ui.IMAGE_STAGE_PENDING
import me.rerere.ai.ui.IMAGE_STAGE_PREVIEW
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.imageStageMetadata
import me.rerere.ai.ui.isTemporaryImagePreview
import me.rerere.ai.ui.withoutTemporaryImagePreviews
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.tools.local.PseudoIoNames
import me.rerere.rikkihub.data.datastore.NetworkSetting
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.utils.JsonInstant
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.JsonObject

class GenerationLoopImagePersistenceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun codexLoop(
        provider: Provider<ProviderSetting>,
        persistGeneratedImage: (suspend (UIMessagePart.Image) -> Result<UIMessagePart.Image>)? = null,
    ): GenerationLoop = GenerationLoop(
        context = FakeContext(tempFolder.newFolder()),
        providerManager = ProviderManager(OkHttpClient(), FakeContext(tempFolder.newFolder())).apply {
            registerProvider("openai", provider)
            registerProvider("codex", provider)
        },
        json = JsonInstant,
        persistGeneratedImage = persistGeneratedImage,
    ).apply {
        statusStrings = StatusStringResolver { resId, args ->
            "status:$resId" + if (args.isNotEmpty()) ":" + args.joinToString(",") else ""
        }
    }

    @Test
    fun `partial image persistence failure keeps text and first persisted image marks INCOMPLETE and blocks unconfirmed local tool`() =
        runBlocking {
            val model = testChatModel()
            val settings = testSettings(model).copy(networkSetting = NetworkSetting(enableAutoRetry = false))
            val toolExecutions = AtomicInteger(0)
            val trackingTool = Tool(
                name = "echo_tool",
                description = "echo",
                parameters = { InputSchema.Obj(properties = JsonObject(emptyMap()), required = null) },
                execute = {
                    toolExecutions.incrementAndGet()
                    listOf(UIMessagePart.Text("ran"))
                },
            )

            val attempt = ScriptedAttempt(
                chunks = listOf(
                    StreamChunk.TextStart("t1"),
                    StreamChunk.TextDelta("t1", "Here are your images."),
                    StreamChunk.TextEnd("t1"),
                    StreamChunk.ImageStart("img_1", metadata = imageStageMetadata(IMAGE_STAGE_PENDING)),
                    StreamChunk.ImageSnapshot("img_1", "PREVIEW_1", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW), mimeType = "image/png"),
                    StreamChunk.ImageSnapshot("img_1", "FINAL_OK_1", metadata = null, mimeType = "image/png"),
                    StreamChunk.ImageEnd("img_1"),
                    StreamChunk.ImageStart("img_2", metadata = imageStageMetadata(IMAGE_STAGE_PENDING)),
                    StreamChunk.ImageSnapshot("img_2", "PREVIEW_2", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW), mimeType = "image/png"),
                    StreamChunk.ImageSnapshot("img_2", "FINAL_BAD_2", metadata = null, mimeType = "image/png"),
                    StreamChunk.ImageEnd("img_2"),
                    StreamChunk.ToolCallStart("call_1", "echo_tool"),
                    StreamChunk.ToolCallDelta("call_1", inputDelta = "{}"),
                    StreamChunk.ToolCallEnd("call_1"),
                    StreamChunk.Usage(UsageUpdate(promptTokens = 10, completionTokens = 20, totalTokens = 30)),
                    StreamChunk.Finish("completed"),
                )
            )
            val provider = ScriptedProvider(ArrayDeque(listOf(attempt)))
            val persistedCalls = mutableListOf<String>()
            val loop = codexLoop(provider) { image ->
                persistedCalls += image.url
                if ("FINAL_OK_1" in image.url) {
                    Result.success(image.copy(url = "file:///upload/img1.png", metadata = null))
                } else {
                    Result.failure(IOException("truncated image payload"))
                }
            }

            val events = mutableListOf<GenerationChunk>()
            loop.generateText(
                settings = settings,
                model = model,
                messages = listOf(UIMessage.user("draw two cats")),
                assistant = testAssistant(streamOutput = true),
                tools = listOf(trackingTool),
            ).collect { events += it }

            assertEquals(2, persistedCalls.size)
            assertEquals("unconfirmed local tool must NOT run on partial image failure", 0, toolExecutions.get())

            val finalMessages = events.filterIsInstance<GenerationChunk.Messages>().last().messages
            val reply = finalMessages.last()
            assertEquals(MessageStopReason.INCOMPLETE, reply.stopReason)
            assertNotNull(reply.finishedAt)
            assertEquals(TokenUsage(promptTokens = 10, completionTokens = 20, totalTokens = 30), reply.usage)
            assertFalse("no data: URL may survive final reply", reply.hasBase64Part())

            val texts = reply.parts.filterIsInstance<UIMessagePart.Text>()
            assertEquals(listOf("Here are your images."), texts.map { it.text })

            val images = reply.parts.filterIsInstance<UIMessagePart.Image>()
            assertEquals(1, images.size)
            assertEquals("file:///upload/img1.png", images.single().url)
            assertFalse(images.single().isTemporaryImagePreview())
            assertTrue("unexecuted local tool must be stripped/blocked", reply.getTools().isEmpty())

            val stepFinished = events.filterIsInstance<GenerationChunk.StepFinished>().single()
            assertEquals(IMAGE_GENERATION_FAILED_FINISH_REASON, stepFinished.finishReason)
            assertEquals(0, stepFinished.pendingToolCount)

            val end = events.filterIsInstance<GenerationChunk.GenerationEnd>().single()
            assertEquals(GenerationChunk.GenerationEnd.Reason.COMPLETED, end.reason)
        }

    @Test
    fun `total image persistence failure with no text or valid image fails explicitly without retry or empty success`() =
        runBlocking {
            val model = testChatModel()
            val settings = testSettings(model).copy(networkSetting = NetworkSetting(enableAutoRetry = true))
            val attempt = ScriptedAttempt(
                chunks = listOf(
                    StreamChunk.ImageStart("img_1", metadata = imageStageMetadata(IMAGE_STAGE_PENDING)),
                    StreamChunk.ImageSnapshot("img_1", "BAD_BYTES", metadata = null, mimeType = "image/png"),
                    StreamChunk.ImageEnd("img_1"),
                    StreamChunk.Finish("completed"),
                )
            )
            val provider = ScriptedProvider(ArrayDeque(listOf(attempt)))
            val loop = codexLoop(provider) {
                Result.failure(IllegalArgumentException("corrupted image"))
            }

            val events = mutableListOf<GenerationChunk>()
            val error = runCatching {
                loop.generateText(
                    settings = settings,
                    model = model,
                    messages = listOf(UIMessage.user("draw a cat")),
                    assistant = testAssistant(streamOutput = true),
                ).collect { events += it }
            }.exceptionOrNull()

            assertTrue("expected ImageGenerationFailedException, got $error", error is ImageGenerationFailedException)
            assertEquals("must not auto-retry explicit image failure", 1, provider.streamAttempts.size)
            assertTrue(events.filterIsInstance<GenerationChunk.StepFinished>().isEmpty())
            assertTrue(events.filterIsInstance<GenerationChunk.GenerationEnd>().isEmpty())
        }

    @Test
    fun `codex with streamOutput false uses streamText suppresses previews and retains persisted first image on cancel`() =
        runBlocking {
            val model = Model(modelId = "gpt-5.4", abilities = listOf(ModelAbility.TOOL))
            val codexSetting = ProviderSetting.Codex(models = listOf(model))
            val settings = Settings(
                providers = listOf(codexSetting),
                networkSetting = NetworkSetting(enableAutoRetry = false),
            )
            val secondPreviewEmitted = CompletableDeferred<Unit>()
            var streamCalls = 0
            var generateCalls = 0
            val provider = object : Provider<ProviderSetting> by ScriptedProvider(ArrayDeque()) {
                override suspend fun generateText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): me.rerere.ai.provider.TextGenerationResult {
                    generateCalls++
                    error("Codex main chat must use streamText even when streamOutput=false")
                }

                override suspend fun streamText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): Flow<StreamChunk> = flow {
                    streamCalls++
                    emit(StreamChunk.ImageStart("img_1", metadata = imageStageMetadata(IMAGE_STAGE_PENDING)))
                    emit(StreamChunk.ImageSnapshot("img_1", "PREVIEW_1", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW), mimeType = "image/png"))
                    emit(StreamChunk.ImageSnapshot("img_1", "FINAL_1", metadata = null, mimeType = "image/png"))
                    emit(StreamChunk.ImageEnd("img_1"))
                    emit(StreamChunk.ImageStart("img_2", metadata = imageStageMetadata(IMAGE_STAGE_PENDING)))
                    emit(StreamChunk.ImageSnapshot("img_2", "PREVIEW_2", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW), mimeType = "image/png"))
                    secondPreviewEmitted.complete(Unit)
                    awaitCancellation()
                }
            }

            val loop = codexLoop(provider) { image ->
                assertTrue("FINAL_1" in image.url)
                Result.success(image.copy(url = "file:///upload/codex_first.png", metadata = null))
            }

            val collectorMessages = mutableListOf<List<UIMessage>>()
            val observerMessages = mutableListOf<List<UIMessage>>()
            val retainedRef = AtomicReference<List<UIMessage>?>(null)

            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                loop.generateTextObserved(
                    settings = settings,
                    model = model,
                    messages = listOf(UIMessage.user("draw two images")),
                    assistant = testAssistant(streamOutput = false),
                    eventsObserver = GenerationEventObserver { chunk ->
                        if (chunk is GenerationChunk.Messages) observerMessages += chunk.messages
                    },
                    onCancelledRetainedReply = { retained -> retainedRef.set(retained) },
                ).collect { chunk ->
                    if (chunk is GenerationChunk.Messages) collectorMessages += chunk.messages
                }
            }

            secondPreviewEmitted.await()
            assertEquals("streamOutput=false must not broadcast previews before cancel", 0, collectorMessages.size)
            assertEquals("streamOutput=false must not emit observer previews before cancel", 0, observerMessages.size)

            job.cancelAndJoin()

            assertEquals(1, streamCalls)
            assertEquals(0, generateCalls)

            val retained = retainedRef.get()
            assertNotNull("cancelled non-stream Codex turn must retain first persisted image", retained)
            val reply = retained!!.last()
            assertFalse("temporary preview for image 2 must be stripped", reply.hasBase64Part())
            val images = reply.parts.filterIsInstance<UIMessagePart.Image>()
            assertEquals(1, images.size)
            assertEquals("file:///upload/codex_first.png", images.single().url)
            assertFalse(images.single().isTemporaryImagePreview())
            assertEquals(1, observerMessages.size)
            assertEquals(reply.parts, observerMessages.single().last().parts)
        }

    @Test
    fun `settleInterruptedAttempt preserves persisted image and strips temporary previews and retry branch never poisons DB`() =
        runBlocking {
            val onlyPreview = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Image("data:image/png;base64,AAA", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW)),
                ),
            )
            assertNull(onlyPreview.settleInterruptedAttempt(0, null, JsonInstant))

            val persistedAndPreview = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Image("file:///upload/saved.png"),
                    UIMessagePart.Image("data:image/png;base64,BBB", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW)),
                ),
            )
            val settled = persistedAndPreview.settleInterruptedAttempt(0, null, JsonInstant)
            assertNotNull(settled)
            assertFalse(settled!!.hasBase64Part())
            assertEquals(listOf(UIMessagePart.Image("file:///upload/saved.png")), settled.parts)

            // End-to-end auto-retry: attempt 1 persists image 1, shows preview 2, then drops network ->
            // preserved interrupted branch keeps image 1 (file://) without preview 2 data: poisoning!
            val model = testChatModel()
            val settings = testSettings(model).copy(networkSetting = NetworkSetting(enableAutoRetry = true))
            val attempt1 = ScriptedAttempt(
                chunks = listOf(
                    StreamChunk.ImageStart("img_1", metadata = imageStageMetadata(IMAGE_STAGE_PENDING)),
                    StreamChunk.ImageSnapshot("img_1", "FINAL_1", metadata = null, mimeType = "image/png"),
                    StreamChunk.ImageEnd("img_1"),
                    StreamChunk.ImageStart("img_2", metadata = imageStageMetadata(IMAGE_STAGE_PENDING)),
                    StreamChunk.ImageSnapshot("img_2", "PREVIEW_2", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW), mimeType = "image/png"),
                ),
                errorAfter = IOException("network reset"),
            )
            val attempt2 = textStepScript("Retry succeeded", id = "t2")
            val provider = ScriptedProvider(ArrayDeque(listOf(attempt1, attempt2)))
            val loop = codexLoop(provider) { image ->
                Result.success(image.copy(url = "file:///upload/retry_img1.png", metadata = null))
            }

            val publishedReplies = mutableListOf<UIMessage>()
            loop.generateText(
                settings = settings,
                model = model,
                messages = listOf(UIMessage.user("draw")),
                assistant = testAssistant(streamOutput = true),
            ).collect { chunk ->
                if (chunk is GenerationChunk.Messages) publishedReplies += chunk.messages.last()
            }

            val attempt1Id = publishedReplies.first().id
            val attempt2Reply = publishedReplies.last()
            assertTrue("retry must allocate a fresh assistant message id", attempt2Reply.id != attempt1Id)
            assertEquals("Retry succeeded", attempt2Reply.toText())

            // The final preserved frame of attempt 1 (right before retry) must have finishedAt != null,
            // keep image 1 as file://, and contain ZERO base64 temporary previews.
            val preservedAttempt1 = publishedReplies.last { it.id == attempt1Id }
            assertNotNull(preservedAttempt1.finishedAt)
            assertFalse("preserved interrupted branch must not carry base64 preview", preservedAttempt1.hasBase64Part())
            assertEquals(listOf(UIMessagePart.Image("file:///upload/retry_img1.png")), preservedAttempt1.parts)
        }

    @Test
    fun `upstream incomplete image generation strips leftover temporary preview and blocks unconfirmed local tool`() =
        runBlocking {
            val model = testChatModel()
            val settings = testSettings(model).copy(networkSetting = NetworkSetting(enableAutoRetry = false))
            val toolExecutions = AtomicInteger(0)
            val trackingTool = Tool(
                name = "echo_tool",
                description = "echo",
                parameters = { InputSchema.Obj(properties = JsonObject(emptyMap()), required = null) },
                execute = {
                    toolExecutions.incrementAndGet()
                    listOf(UIMessagePart.Text("ran"))
                },
            )
            // Upstream failed image 2 after emitting its preview, so decoder emits Finish("incomplete:image_generation_failed")
            val attempt = ScriptedAttempt(
                chunks = listOf(
                    StreamChunk.ImageStart("img_1", metadata = imageStageMetadata(IMAGE_STAGE_PENDING)),
                    StreamChunk.ImageSnapshot("img_1", "FINAL_1", metadata = null, mimeType = "image/png"),
                    StreamChunk.ImageEnd("img_1"),
                    StreamChunk.ImageStart("img_2", metadata = imageStageMetadata(IMAGE_STAGE_PENDING)),
                    StreamChunk.ImageSnapshot("img_2", "PREVIEW_2", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW), mimeType = "image/png"),
                    StreamChunk.ToolCallStart("call_1", "echo_tool"),
                    StreamChunk.ToolCallDelta("call_1", inputDelta = "{}"),
                    StreamChunk.Usage(UsageUpdate(promptTokens = 5, completionTokens = 8, totalTokens = 13)),
                    StreamChunk.Finish(IMAGE_GENERATION_FAILED_FINISH_REASON),
                )
            )
            val provider = ScriptedProvider(ArrayDeque(listOf(attempt)))
            val loop = codexLoop(provider) { image ->
                Result.success(image.copy(url = "file:///upload/upstream_ok_1.png", metadata = null))
            }

            val events = mutableListOf<GenerationChunk>()
            loop.generateText(
                settings = settings,
                model = model,
                messages = listOf(UIMessage.user("draw two")),
                assistant = testAssistant(streamOutput = true),
                tools = listOf(trackingTool),
            ).collect { events += it }

            assertEquals(0, toolExecutions.get())
            val reply = events.filterIsInstance<GenerationChunk.Messages>().last().messages.last()
            assertEquals(MessageStopReason.INCOMPLETE, reply.stopReason)
            assertNotNull(reply.finishedAt)
            assertFalse("leftover preview for failed image 2 must be stripped", reply.hasBase64Part())
            assertEquals(listOf(UIMessagePart.Image("file:///upload/upstream_ok_1.png")), reply.parts)
            assertEquals(TokenUsage(promptTokens = 5, completionTokens = 8, totalTokens = 13), reply.usage)
            assertEquals(
                IMAGE_GENERATION_FAILED_FINISH_REASON,
                events.filterIsInstance<GenerationChunk.StepFinished>().single().finishReason,
            )
        }

    @Test
    fun `ImageGenerationFailedException message never leaks local file path from disk IOException`() =
        runBlocking {
            val model = testChatModel()
            val settings = testSettings(model).copy(networkSetting = NetworkSetting(enableAutoRetry = false))
            val attempt = ScriptedAttempt(
                chunks = listOf(
                    StreamChunk.ImageStart("img_1", metadata = imageStageMetadata(IMAGE_STAGE_PENDING)),
                    StreamChunk.ImageSnapshot("img_1", "FINAL_BYTES", metadata = null, mimeType = "image/png"),
                    StreamChunk.ImageEnd("img_1"),
                    StreamChunk.Finish("completed"),
                )
            )
            val provider = ScriptedProvider(ArrayDeque(listOf(attempt)))
            val diskError = IOException("open failed: ENOSPC (/data/user/0/me.rerere.rikkihub/files/upload/secret-uuid.png)")
            val loop = codexLoop(provider) { Result.failure(diskError) }

            val error = runCatching {
                loop.generateText(
                    settings = settings,
                    model = model,
                    messages = listOf(UIMessage.user("draw")),
                    assistant = testAssistant(streamOutput = true),
                ).collect {}
            }.exceptionOrNull()

            assertTrue("expected ImageGenerationFailedException, got $error", error is ImageGenerationFailedException)
            assertFalse(
                "Exception message leaked internal path: ${error?.message}",
                error?.message.orEmpty().contains("/data/user/0/"),
            )
            assertFalse(
                "Exception message leaked filename: ${error?.message}",
                error?.message.orEmpty().contains("secret-uuid.png"),
            )
            assertTrue("Original IOException must remain in cause for internal diagnostics", error?.cause === diskError)
        }

    @Test
    fun `partial image failure blocks tavern script handleFunctions and pseudo tools before any function runs`() =
        runBlocking {
            val executedOldTool = UIMessagePart.Tool(
                toolCallId = "old_call",
                toolName = "prev_tool",
                input = "{}",
                output = listOf(UIMessagePart.Text("already done")),
            )
            val scriptToolCall = UIMessagePart.Tool(
                toolCallId = "script_call_1",
                toolName = "tavern_fn",
                input = """{"action":"mutate"}""",
            )
            val pseudoWriteCall = UIMessagePart.Tool(
                toolCallId = "pseudo_call_1",
                toolName = "pseudo_write",
                input = """{"content":"hello"}""",
            )
            val replyWithTools = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    executedOldTool,
                    UIMessagePart.Text("Partial image ok"),
                    UIMessagePart.Image("file:///upload/ok.png"),
                    UIMessagePart.Image("data:image/png;base64,TEMP", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW)),
                    scriptToolCall,
                    pseudoWriteCall,
                ),
            )
            var reportedReply: UIMessage? = null
            var scriptHandlerCalls = 0
            val partialSettled = settleReceivedStep(
                receivedReply = replyWithTools,
                newPartsFrom = 1,
                finishReason = IMAGE_GENERATION_FAILED_FINISH_REASON,
                pseudoIo = PseudoIoNames(read = "pseudo_read", write = "pseudo_write"),
                json = JsonInstant,
                texts = PromptTexts.ORIGINAL_EN,
                reportResponse = { reportedReply = it },
                handleScriptFunctions = {
                    scriptHandlerCalls++
                    it
                },
            )

            assertEquals("Tavern script handleFunctions must NEVER be called on partial image failure", 0, scriptHandlerCalls)
            assertNotNull("reportResponse should still observe the cleaned reply", reportedReply)
            assertFalse("reportedReply must have unexecuted tools stripped", reportedReply!!.parts.any { it is UIMessagePart.Tool && !it.isExecuted })
            assertFalse("reportedReply must have temporary preview stripped", reportedReply.hasBase64Part())
            assertFalse(partialSettled.retry)
            assertEquals(
                listOf(
                    executedOldTool,
                    UIMessagePart.Text("Partial image ok"),
                    UIMessagePart.Image("file:///upload/ok.png"),
                ),
                partialSettled.message.parts,
            )

            // Normal completed step MUST still invoke tavern script handleFunctions
            var normalScriptCalls = 0
            val normalSettled = settleReceivedStep(
                receivedReply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(scriptToolCall)),
                newPartsFrom = 0,
                finishReason = "completed",
                pseudoIo = null,
                json = JsonInstant,
                texts = PromptTexts.ORIGINAL_EN,
                handleScriptFunctions = { msg ->
                    normalScriptCalls++
                    msg.copy(parts = listOf(UIMessagePart.Text("script ran")))
                },
            )
            assertEquals(1, normalScriptCalls)
            assertEquals("script ran", normalSettled.message.toText())
        }

    @Test
    fun `direct final image without preview exposes only pending temporary stage while persistence is suspended`() =
        runBlocking {
            val model = testChatModel()
            val settings = testSettings(model).copy(networkSetting = NetworkSetting(enableAutoRetry = false))
            val persistEntered = CompletableDeferred<Unit>()
            val allowPersistFinish = CompletableDeferred<Unit>()
            val attempt = ScriptedAttempt(
                chunks = listOf(
                    // No added/partial preview before final image: decoder emits ImageStart(PENDING) + ImageSnapshot(FINAL) + ImageEnd
                    StreamChunk.ImageStart("im_direct", metadata = imageStageMetadata(IMAGE_STAGE_PENDING)),
                    StreamChunk.ImageSnapshot("im_direct", "FINAL_DIRECT", metadata = null, mimeType = "image/png"),
                    StreamChunk.ImageEnd("im_direct"),
                    StreamChunk.Finish("completed"),
                )
            )
            val provider = ScriptedProvider(ArrayDeque(listOf(attempt)))
            val loop = codexLoop(provider) { image ->
                persistEntered.complete(Unit)
                allowPersistFinish.await()
                Result.success(image.copy(url = "file:///upload/direct_final.png", metadata = null))
            }

            val latestPublished = AtomicReference<UIMessage?>(null)
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                loop.generateText(
                    settings = settings,
                    model = model,
                    messages = listOf(UIMessage.user("draw")),
                    assistant = testAssistant(streamOutput = true),
                ).collect { chunk ->
                    if (chunk is GenerationChunk.Messages) {
                        latestPublished.set(chunk.messages.last())
                    }
                }
            }

            persistEntered.await()
            val midWrite = latestPublished.get()
            if (midWrite != null) {
                // Any base64 placeholder exposed while disk IO is running MUST carry temporary stage metadata
                // so markStopped() and projectForPersistence() strip it without hitting DB hasBase64Part() assert.
                assertTrue(midWrite.parts.filterIsInstance<UIMessagePart.Image>().all { it.isTemporaryImagePreview() })
                assertFalse(midWrite.withoutTemporaryImagePreviews().hasBase64Part())
            }

            allowPersistFinish.complete(Unit)
            job.join()

            val finalMsg = latestPublished.get()!!
            assertFalse(finalMsg.hasBase64Part())
            assertEquals(listOf("file:///upload/direct_final.png"), finalMsg.parts.filterIsInstance<UIMessagePart.Image>().map { it.url })
        }

    @Test
    fun `C-P1-F single image save failure with delayed Finish past coalesce window never publishes finishedAt empty frame`() =
        runBlocking {
            val model = testChatModel()
            val settings = testSettings(model).copy(networkSetting = NetworkSetting(enableAutoRetry = false))
            val delayedProvider = object : Provider<ProviderSetting> {
                override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()
                override suspend fun generateText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ) = error("streaming only")
                override suspend fun streamText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): Flow<StreamChunk> = flow {
                    emit(StreamChunk.ImageStart("img_1", metadata = imageStageMetadata(IMAGE_STAGE_PENDING)))
                    emit(StreamChunk.ImageSnapshot("img_1", "FINAL_BAD_BYTES", metadata = null, mimeType = "image/png"))
                    emit(StreamChunk.ImageEnd("img_1"))
                    // Delay longer than STREAM_PREVIEW_COALESCE_MS so Finish would hit shouldFlushNow=true if not suppressed
                    delay(STREAM_PREVIEW_COALESCE_MS + 60L)
                    emit(StreamChunk.Usage(UsageUpdate(promptTokens = 10, completionTokens = 5, totalTokens = 15)))
                    emit(StreamChunk.Finish("completed"))
                }
                override suspend fun generateImage(
                    providerSetting: ProviderSetting,
                    params: me.rerere.ai.provider.ImageGenerationParams,
                ) = error("unused")
            }
            val loop = codexLoop(delayedProvider) {
                Result.failure(IOException("disk full"))
            }

            val publishedMessages = mutableListOf<UIMessage>()
            val err = runCatching {
                loop.generateText(
                    settings = settings,
                    model = model,
                    messages = listOf(UIMessage.user("draw one image")),
                    assistant = testAssistant(streamOutput = true),
                ).collect { chunk ->
                    if (chunk is GenerationChunk.Messages) {
                        publishedMessages += chunk.messages.last()
                    }
                }
            }.exceptionOrNull()

            assertTrue("Expected ImageGenerationFailedException, got $err", err is ImageGenerationFailedException)
            assertTrue(
                "No published message frame may stamp finishedAt when sole image failed persistence",
                publishedMessages.none { it.finishedAt != null },
            )
            val lastPublished = publishedMessages.lastOrNull()
            if (lastPublished != null) {
                assertNull(lastPublished.finishedAt)
                assertTrue(lastPublished.withoutTemporaryImagePreviews().parts.isEmpty())
            }
        }

    @Test
    fun `partial image failure with only confirmed unexecuted function_call fails explicitly without ghost reply while server-executed tool is kept`() =
        runBlocking {
            val model = testChatModel()
            val settings = testSettings(model).copy(networkSetting = NetworkSetting(enableAutoRetry = false))
            val toolExecutions = AtomicInteger(0)
            val trackingTool = Tool(
                name = "echo_tool",
                description = "echo",
                parameters = { InputSchema.Obj(properties = JsonObject(emptyMap()), required = null) },
                execute = {
                    toolExecutions.incrementAndGet()
                    listOf(UIMessagePart.Text("ran"))
                },
            )

            // Case 1: Upstream emits confirmed unexecuted ToolCall + Finish(IMAGE_GENERATION_FAILED_FINISH_REASON) with no text/valid image
            val unexecutedAttempt = ScriptedAttempt(
                chunks = listOf(
                    StreamChunk.ToolCallStart("call_1", "echo_tool"),
                    StreamChunk.ToolCallDelta("call_1", inputDelta = "{}"),
                    StreamChunk.ToolCallEnd("call_1"),
                    StreamChunk.Finish(IMAGE_GENERATION_FAILED_FINISH_REASON),
                )
            )
            val events1 = mutableListOf<GenerationChunk>()
            val err1 = runCatching {
                codexLoop(ScriptedProvider(ArrayDeque(listOf(unexecutedAttempt))))
                    .generateText(
                        settings = settings,
                        model = model,
                        messages = listOf(UIMessage.user("draw")),
                        assistant = testAssistant(streamOutput = true),
                        tools = listOf(trackingTool),
                    ).collect { events1 += it }
            }.exceptionOrNull()
            assertTrue("Expected ImageGenerationFailedException, got $err1", err1 is ImageGenerationFailedException)
            assertEquals("Unexecuted tool must NOT run", 0, toolExecutions.get())
            assertTrue("Must not emit StepFinished for emptied partial failure", events1.filterIsInstance<GenerationChunk.StepFinished>().isEmpty())
            assertTrue("Must not emit GenerationEnd for emptied partial failure", events1.filterIsInstance<GenerationChunk.GenerationEnd>().isEmpty())
            assertTrue(
                "No published preview frame may stamp finishedAt",
                events1.filterIsInstance<GenerationChunk.Messages>().none { it.messages.last().finishedAt != null },
            )

            // Case 2: Server-executed tool (ToolCallOutput) + IMAGE_GENERATION_FAILED_FINISH_REASON IS kept and marks INCOMPLETE
            val executedAttempt = ScriptedAttempt(
                chunks = listOf(
                    StreamChunk.ToolCallStart("call_2", "echo_tool"),
                    StreamChunk.ToolCallDelta("call_2", inputDelta = "{}"),
                    StreamChunk.ToolCallEnd("call_2"),
                    StreamChunk.ToolCallOutput("call_2", "server_done"),
                    StreamChunk.Finish(IMAGE_GENERATION_FAILED_FINISH_REASON),
                )
            )
            val events2 = mutableListOf<GenerationChunk>()
            codexLoop(ScriptedProvider(ArrayDeque(listOf(executedAttempt))))
                .generateText(
                    settings = settings,
                    model = model,
                    messages = listOf(UIMessage.user("draw")),
                    assistant = testAssistant(streamOutput = true),
                    tools = listOf(trackingTool),
                ).collect { events2 += it }
            assertEquals("Server-executed tool must not re-run locally", 0, toolExecutions.get())
            val finalReply = events2.filterIsInstance<GenerationChunk.Messages>().last().messages.last()
            assertEquals(MessageStopReason.INCOMPLETE, finalReply.stopReason)
            assertEquals(1, finalReply.getTools().size)
            assertTrue(finalReply.getTools().single().isExecuted)
        }
}

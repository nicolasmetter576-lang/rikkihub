package me.rerere.rikkihub.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.DEFAULT_MODEL_CONTEXT_LENGTH
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ContextCheckpointKind
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.withTestCleanup
import me.rerere.rikkihub.data.ai.AutoCompressMode
import me.rerere.rikkihub.data.ai.CarryOriginalsMode
import me.rerere.rikkihub.data.ai.CompressionConfig
import me.rerere.rikkihub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkihub.data.creator.CreatorAction
import me.rerere.rikkihub.data.creator.CreatorSkillService
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.datastore.getCurrentChatModel
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.data.management.runtime.ManagementReadiness
import me.rerere.rikkihub.data.management.runtime.ManagementRuntime
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.CARRIED_ORIGINALS_HEADING
import me.rerere.rikkihub.service.CarriedOriginalEdit
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.CompressOrigin
import me.rerere.rikkihub.service.CompressRequest
import me.rerere.rikkihub.service.CompressStatus
import me.rerere.rikkihub.web.dto.toDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.uuid.Uuid

/**
 * Real app process, real Koin graph, real Room/DataStore/GenerationLoop/OkHttp, against
 * the OFFLINE mock OpenAI server on the host (10.0.2.2:18080). No real or paid model.
 *
 * The creator write gate is opened only by the production mechanism: the management startup barrier.
 * Mock server: scripts/mock-openai/mockctl.sh start.
 */
@RunWith(AndroidJUnit4::class)
class LocalMockEndToEndTest {
    private val koin get() = GlobalContext.get()
    private val settings get() = koin.get<SettingsStore>()
    private val createdIds = mutableSetOf<String>()

    private suspend fun withMock(
        config: CompressionConfig = CompressionConfig(),
        contextLength: Int = DEFAULT_MODEL_CONTEXT_LENGTH,
        assistant: Assistant = Assistant(name = "Local mock"),
        block: suspend (ChatService, ConversationRepository, Uuid) -> Unit,
    ) {
        val chat = koin.get<ChatService>()
        val repo = koin.get<ConversationRepository>()
        val model = Model(modelId = "mock-chat", displayName = "Mock chat", contextLength = contextLength,
            abilities = listOf(ModelAbility.TOOL))
        val mockPort = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("mockPort") ?: "18080"
        val provider = ProviderSetting.OpenAI(
            name = "Local mock", apiKey = "mock-key", baseUrl = "http://10.0.2.2:$mockPort/v1", models = listOf(model),
        )
        val selected = assistant.copy(chatModelId = model.id)
        val before = settings.settingsSnapshot()
        val id = Uuid.random()
        chat.addConversationReference(id)
        withTestCleanup(
            { chat.stopGeneration(id) },
            {
                if (chat.cancelCompression(id)) {
                    withTimeout(10_000) {
                        chat.compressStateFlow(id).first {
                            it?.status != CompressStatus.RUNNING && it?.status != CompressStatus.AWAITING_REVIEW
                        }
                    }
                }
            },
            {
                val target = chat.currentCompressState(id)?.targetConversationId
                for (owned in listOfNotNull(id, target)) {
                    if (owned != id) chat.stopGeneration(owned)
                    repo.getConversationById(owned)?.let { repo.deleteConversation(it) }
                    chat.clearConversationErrors(owned)
                }
            },
            { chat.removeConversationReference(id) },
            {
                settings.update { s ->
                    s.copy(
                        assistantId = before.assistantId,
                        assistants = s.assistants.mapNotNull { current ->
                            if (current.id == selected.id) before.assistants.find { it.id == selected.id } else current
                        },
                        providers = s.providers.filterNot { it.id == provider.id },
                        chatModelId = before.chatModelId,
                        fastModelId = before.fastModelId,
                        enableAutoTitle = before.enableAutoTitle,
                        enableSuggestion = before.enableSuggestion,
                        compression = before.compression,
                        quickMessages = s.quickMessages.filterNot { it.id.toString() in createdIds },
                        promptLibrary = s.promptLibrary.filterNot { it.identifier in createdIds },
                    )
                }
            },
        ) {
            settings.update { s ->
                s.copy(
                    providers = s.providers + provider,
                    chatModelId = model.id,
                    fastModelId = model.id,
                    enableAutoTitle = false,
                    enableSuggestion = false,
                    compression = config,
                    assistantId = selected.id,
                    assistants = s.assistants + selected,
                )
            }
            val ready = withTimeout(10_000) {
                settings.settingsFlow.first { it.assistantId == selected.id && it.getCurrentChatModel()?.id == model.id }
            }
            val route = ready.getCurrentChatModel()!!.findProvider(ready.providers)
            assertEquals(provider.id, route?.id)
            assertTrue("Expected the offline mock",
                route is ProviderSetting.OpenAI && route.enabled && route.baseUrl == provider.baseUrl)
            assertEquals(selected.workspaceId, ready.getCurrentAssistant().workspaceId)
            chat.initializeConversation(id)
            val conversation = chat.getConversationFlow(id).value
            assertEquals(selected.id, conversation.assistantId)
            assertEquals(null, conversation.cliSession)
            block(chat, repo, id)
        }
    }

    private suspend fun awaitReply(id: Uuid, timeout: Long = 60_000, done: suspend () -> Boolean) {
        val chat = koin.get<ChatService>()
        withTimeout(timeout) {
            while (!done()) {
                val failure = chat.errors.value.lastOrNull { it.conversationId == id && it.affectsReply }
                if (failure != null && chat.getGenerationJobStateFlow(id).first() == null &&
                    chat.currentCompressState(id)?.status != CompressStatus.RUNNING
                ) throw failure.error
                delay(250)
            }
        }
    }

    /** Real gate only: the app's own management startup barrier. */
    private suspend fun requireRealReadiness() {
        koin.get<ManagementRuntime>().ensureStarted()
        withTimeout(30_000) { while (!ManagementReadiness.mutationBaseAccepted) delay(100) }
    }

    @Test(timeout = 180_000) fun consecutiveTurnsPersistWithoutVersionConflicts() = runBlocking {
        withMock { chat, repo, id ->
            for (turn in 1..3) {
                chat.sendMessage(id, listOf(UIMessagePart.Text("turn $turn")))
                awaitReply(id) {
                    val saved = repo.getConversationById(id)
                    val assistantTexts = saved?.currentMessages?.filter { it.role.name == "ASSISTANT" }
                        ?.map { it.parts.filterIsInstance<UIMessagePart.Text>().joinToString { p -> p.text } }.orEmpty()
                    assistantTexts.size == turn && assistantTexts.last().contains("turn $turn") &&
                        chat.getConversationFlow(id).value.currentMessages.size == turn * 2
                }
            }
            // StepFinished already persists the text. Stream completion saves one more revision.
            withTimeout(60_000) { chat.getGenerationJobStateFlow(id).first { it == null } }
            chat.errors.value.lastOrNull { it.conversationId == id && it.affectsReply }?.let { throw it.error }
            val saved = checkNotNull(repo.getConversationById(id))
            val live = chat.getConversationFlow(id).value
            assertEquals(6, saved.currentMessages.size)
            assertTrue("durable revision advanced with every write", saved.revision >= 3)
            assertEquals(saved.revision, live.revision)
            val last = saved.currentMessages.last()
            assertEquals(MessageRole.ASSISTANT, last.role)
            assertTrue(last.finishedAt != null && last.stopReason == null && last.toText().contains("turn 3"))
            assertEquals(last.id, live.currentMessages.last().id)
            assertEquals(last.toText(), live.currentMessages.last().toText())
            // The exact runtime -> Room -> decoded message -> Web DTO path must retain coverage.
            saved.currentMessages.filter { it.role == MessageRole.ASSISTANT }.forEach { message ->
                assertEquals(true, message.usageComplete)
                assertEquals(1, message.stepCount)
                val usage = checkNotNull(message.usage)
                assertEquals(5, usage.completionTokens)
                assertEquals(usage.promptTokens + 5, usage.totalTokens)
                assertEquals(usage, message.lastUsage)
                assertTrue(checkNotNull(message.generationTimeMs) >= 0)
                assertEquals(true, message.toDto().usageComplete)
            }
        }
    }

    /** A conversation confined to its working directory sees nothing else, end to end. */
    @Test(timeout = 15 * 60_000) fun confinedConversationOnlySeesSelectedDirectory() = runBlocking {
        org.junit.Assume.assumeTrue(
            androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("rootfs") != "false")
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val workspaces = koin.get<me.rerere.rikkihub.data.repository.WorkspaceRepository>()
        val workspace = workspaces.create("itest-scope-chat-${System.currentTimeMillis()}")
        val upload = java.io.File(context.filesDir, "upload/${Uuid.random()}/itest-note.txt")
        withTestCleanup(
            { upload.delete(); upload.parentFile!!.delete() },
            { workspaces.delete(workspace.id) },
        ) {
            assertTrue(workspaces.installRootfs(workspace.id,
                me.rerere.rikkihub.data.workspace.defaultRootfsUrl()))
            val files = java.io.File(context.filesDir.canonicalFile, "workspaces/${workspace.root}/files")
            java.io.File(files, "a/b").mkdirs()
            java.io.File(files, "other").mkdirs()
            java.io.File(files, "other/secret.txt").writeText("TOPSECRET")
            upload.parentFile!!.mkdirs()
            upload.writeText("note body")
            withMock(assistant = Assistant(name = "Scoped mock", workspaceId = Uuid.parse(workspace.id))) { chat, repo, id ->
                chat.updateConversationMetadata(id, me.rerere.rikkihub.web.dto.ConversationMetadataPatch(
                    patchedWorkspaceCwd = true, workspaceCwd = "/workspace/a/b", workspaceCwdScoped = true))
                chat.sendMessage(id, listOf(
                    UIMessagePart.Text("probe [[script:scoped_probe]]"),
                    UIMessagePart.Document(upload.toURI().toString(), "itest-note.txt", "text/plain"),
                ))
                var parts: List<UIMessagePart> = emptyList()
                awaitReply(id, 180_000) {
                    parts = repo.getConversationById(id)?.currentMessages?.flatMap { it.parts }.orEmpty()
                    parts.any { it is UIMessagePart.Text && it.text.contains("probed") }
                }
                val tools = parts.filterIsInstance<UIMessagePart.Tool>()
                fun outputOf(index: Int) = tools[index].output.filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
                assertEquals(4, tools.size)
                assertTrue(tools.indices.none { outputOf(it).contains("TOPSECRET") })
                val shell = outputOf(0)
                assertTrue(shell, shell.contains("/workspace/a/b") && shell.contains("ROOT:\\na\\n"))
                // JSON-encoded stdout: a `find` hit would appear as "...secret.txt\n".
                assertFalse(shell, shell.contains("secret.txt\\n"))
                assertTrue(shell, shell.contains("itest-note.txt")) // attachment copied into the scope
                assertTrue(outputOf(1), outputOf(1).contains("outside the selected working directory"))
                assertTrue(outputOf(2), outputOf(2).contains("outside the selected working directory"))
                assertFalse(java.io.File(files, "other/new.txt").exists())
                assertEquals("made", java.io.File(files, "a/b/made.txt").readText())
                assertEquals("note body", java.io.File(files, "a/b/itest-note.txt").readText())
                val document = parts.filterIsInstance<UIMessagePart.Document>().single()
                assertEquals("/workspace/a/b/itest-note.txt",
                    document.metadata?.get("workspacePath")?.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
            }
        }
    }

    private suspend fun creatorTurn(id: Uuid, prompt: String, done: (List<UIMessagePart>) -> Boolean) {
        val chat = koin.get<ChatService>()
        val repo = koin.get<ConversationRepository>()
        chat.sendMessage(id, listOf(UIMessagePart.Text(prompt)))
        awaitReply(id, 90_000) {
            val reply = repo.getConversationById(id)?.currentMessages?.lastOrNull()
            reply?.role == MessageRole.ASSISTANT && done(reply.parts) && chat.getGenerationJobStateFlow(id).first() == null
        }
    }

    @Test(timeout = 180_000) fun creatorSkillAppliesAndUndoesFromTheOriginalReply() = runBlocking {
        requireRealReadiness()
        val assistant = Assistant(name = "Local mock", enabledSkills = setOf(SkillManager.CONFIGURATION))
        withMock(assistant = assistant) { _, repo, id ->
            val service = koin.get<CreatorSkillService>()
            val initial = settings.settingsSnapshot().quickMessages
            creatorTurn(id, "please add a greeting and enable it for yourself [[script:creator_create_qm]]") { parts ->
                parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("Greeting request finished") }
            }
            val after = settings.settingsSnapshot()
            val added = after.quickMessages.filter { it.title == "Mock greeting" && it !in initial }
            createdIds += added.map { it.id.toString() }
            assertTrue(added.single().id in after.getCurrentAssistant().quickMessageIds)
            val result = service.results(id).single()
            assertEquals(repo.getConversationById(id)!!.currentMessages.last().id.toString(), result.messageId)
            assertEquals(listOf("applied"), result.items.map { it.status })

            settings.update { s ->
                s.copy(assistants = s.assistants.map {
                    if (it.id == assistant.id) it.copy(enabledSkills = emptySet()) else it
                })
            }
            val undone = service.act(CreatorAction(id.toString(), result.messageId, result.revision, "undo"))
            assertEquals(listOf("undone"), undone.items.map { it.status })
            val restored = settings.settingsSnapshot()
            assertEquals(initial, restored.quickMessages)
            assertFalse(added.single().id in restored.getCurrentAssistant().quickMessageIds)
            assertTrue(restored.getCurrentAssistant().enabledSkills.isEmpty())
        }
    }

    @Test(timeout = 240_000) fun creatorBatchAppliesIndependentChangesAndReportsResultsToTheModel() = runBlocking {
        requireRealReadiness()
        val assistant = Assistant(name = "Local mock", enabledSkills = setOf(SkillManager.CONFIGURATION))
        withMock(assistant = assistant) { _, repo, id ->
            val initial = settings.settingsSnapshot()
            creatorTurn(id, "set up a greeting and a brief mode [[script:creator_batch]]") { parts ->
                parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("Batch request finished") }
            }
            val after = settings.settingsSnapshot()
            val messages = after.quickMessages.filter { it.title == "Mock batch greeting" && it !in initial.quickMessages }
            val entries = after.promptLibrary.filter { it.name == "Mock batch mode" && it !in initial.promptLibrary }
            createdIds += messages.map { it.id.toString() }
            createdIds += entries.map { it.identifier }
            assertEquals(1, messages.size)
            assertEquals(me.rerere.tavern.core.PromptRole.USER, entries.single().role)
            val result = koin.get<CreatorSkillService>().results(id).single()
            assertEquals(listOf("applied", "applied"), result.items.map { it.status })

            creatorTurn(id, "[[probe:creator]]") { parts ->
                parts.filterIsInstance<UIMessagePart.Text>().any { it.text.startsWith("probe tools=") }
            }
            val probe = repo.getConversationById(id)!!.currentMessages.last()
                .parts.filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
            assertEquals(probe, "probe tools=${CreatorAssistantDefinition.ToolIds.ALL.sorted().joinToString(",")}; applied=2", probe)
        }
    }

    @Test(timeout = 120_000) fun creatorConversationCannotRunUndeclaredTool() = runBlocking {
        requireRealReadiness()
        withMock(assistant = Assistant(name = "Local mock", enabledSkills = setOf(SkillManager.CONFIGURATION))) { _, repo, id ->
            creatorTurn(id, "[[script:creator_forged_tool]]") { parts ->
                parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("done") }
            }
            val forged = checkNotNull(repo.getConversationById(id)).currentMessages.flatMap { it.parts }
                .filterIsInstance<UIMessagePart.Tool>().filter { it.toolName == "workspace_bash" }
            assertTrue("an undeclared tool never runs a command",
                forged.all { part -> part.output.filterIsInstance<UIMessagePart.Text>().none { it.text.contains("uid=") } })
        }
    }

    /** Sends [text] and waits until the saved conversation has [expectedMessages] messages, the last from the assistant. */
    private suspend fun sendAndAwait(id: Uuid, text: String, expectedMessages: Int) {
        val chat = koin.get<ChatService>()
        val repo = koin.get<ConversationRepository>()
        chat.sendMessage(id, listOf(UIMessagePart.Text(text)))
        awaitReply(id) {
            val saved = repo.getConversationById(id)?.currentMessages.orEmpty()
            val idle = chat.getGenerationJobStateFlow(id).first() == null &&
                chat.getMessageQueueFlow(id).value.messages.isEmpty()
            idle && saved.size == expectedMessages && saved.last().role == MessageRole.ASSISTANT
        }
    }

    /**
     * Compression runs as a service task. A message sent meanwhile waits in the queue and goes out
     * after it. Nothing is deleted: a summary checkpoint is inserted after the last node, and the next
     * request starts from it (the summary request itself is the chat request plus one instruction).
     */
    @Test(timeout = 240_000) fun backgroundCompressionQueuesMessagesAndInsertsCheckpoint() = runBlocking {
        withMock { chat, repo, id ->
            sendAndAwait(id, "first", 2)
            sendAndAwait(id, "second", 4)
            sendAndAwait(id, "third", 6)
            val before = checkNotNull(repo.getConversationById(id))
            val originalIds = before.messageNodes.map { it.id }

            // The mock holds a summary request carrying this marker back ~4 s.
            chat.startCompression(id, CompressRequest(additionalPrompt = "[[compress:slow]]"), CompressOrigin.APP)
            assertEquals(CompressStatus.RUNNING, chat.currentCompressState(id)?.status)
            chat.sendMessage(id, listOf(UIMessagePart.Text("after compression")))
            delay(1_000)
            assertEquals(CompressStatus.RUNNING, chat.currentCompressState(id)?.status)
            assertEquals("held while compressing", 1, chat.getMessageQueueFlow(id).value.messages.size)
            assertEquals(6, chat.getConversationFlow(id).value.currentMessages.size)

            withTimeout(60_000) { while (chat.currentCompressState(id)?.status == CompressStatus.RUNNING) delay(100) }
            assertEquals(chat.currentCompressState(id)?.errorMessage, CompressStatus.SUCCEEDED, chat.currentCompressState(id)?.status)

            // 6 originals + checkpoint + the released message and its reply
            awaitReply(id) {
                val saved = repo.getConversationById(id)?.currentMessages.orEmpty()
                saved.size == 9 && saved.last().role == MessageRole.ASSISTANT
            }
            val after = checkNotNull(repo.getConversationById(id))
            assertEquals(originalIds, after.messageNodes.take(6).map { it.id })
            val summary = after.messageNodes[6].currentMessage
            assertTrue(summary.isContextCheckpoint)
            assertEquals(MessageRole.USER, summary.role)
            // the summary request saw the whole history (3 user + 3 assistant messages)
            assertTrue(summary.toText(), summary.toText().contains("summary ready (3 user / 3 assistant messages)"))
            val reply = after.currentMessages.last().toText()
            assertTrue(reply, reply.contains("after compression"))
        }
    }

    /** Waits until the saved conversation has [size] messages, the last from the assistant. */
    private suspend fun awaitSaved(repo: ConversationRepository, id: Uuid, size: Int): List<UIMessage> {
        var saved = emptyList<UIMessage>()
        awaitReply(id) {
            saved = repo.getConversationById(id)?.currentMessages.orEmpty()
            saved.size == size && saved.last().role == MessageRole.ASSISTANT
        }
        return saved
    }

    /**
     * Automatic mode: once the last reply's reported usage plus the pending message crosses the trigger,
     * sending compresses first (the message waits in the queue) and goes out after the checkpoint.
     * Budget = 2000 - 1000 output reserve - 100 margin = 900; after two turns the mock reports >= 305 tokens.
     */
    @Test(timeout = 240_000) fun automaticCompressionRunsBeforeTheMessageThatCrossesTheTrigger() = runBlocking {
        withMock(CompressionConfig(mode = AutoCompressMode.AUTO, triggerPercent = 30, targetPercent = 20, keepRecent = 0), 2_000) { chat, repo, id ->
            sendAndAwait(id, "first", 2)
            sendAndAwait(id, "second", 4)
            chat.sendMessage(id, listOf(UIMessagePart.Text("third")))
            val saved = awaitSaved(repo, id, 7)
            assertTrue("checkpoint before the third message", saved[4].isContextCheckpoint)
            assertTrue(saved[4].toText(), saved[4].toText().contains("summary ready (2 user / 2 assistant messages)"))
            assertTrue(saved[6].toText(), saved[6].toText().contains("third"))
            assertEquals(CompressOrigin.AUTO, chat.currentCompressState(id)?.origin)
        }
    }

    /**
     * Notify-only mode: the same crossing raises a hint and the message is sent without compressing.
     * While the hint is open it follows the usage; once dismissed it stays away until the next checkpoint.
     */
    @Test(timeout = 180_000) fun notifyOnlyModeRaisesAHintAndSendsAsUsual() = runBlocking {
        withMock(CompressionConfig(mode = AutoCompressMode.NOTIFY, triggerPercent = 30, targetPercent = 20), 2_000) { chat, repo, id ->
            sendAndAwait(id, "first", 2)
            sendAndAwait(id, "second", 4)
            assertEquals(null, chat.compressSuggestionFlow(id).value)
            sendAndAwait(id, "third", 6)
            val hint = chat.compressSuggestionFlow(id).value
            assertTrue("hint after crossing the trigger: $hint", hint != null && hint.percent >= 30 && hint.exact)
            assertTrue(repo.getConversationById(id)!!.currentMessages.none { it.isContextCheckpoint })
            sendAndAwait(id, "fourth", 8)
            val updated = chat.compressSuggestionFlow(id).value
            assertTrue("open hint follows the usage: $hint -> $updated", updated != null && updated.percent > hint!!.percent)
            chat.dismissCompressSuggestion(id)
            assertEquals(null, chat.compressSuggestionFlow(id).value)
            sendAndAwait(id, "fifth", 10)
            assertEquals("dismissed hint stays away", null, chat.compressSuggestionFlow(id).value)
        }
    }

    /** Review before applying: the summary waits; applying inserts the edited text, discarding changes nothing. */
    @Test(timeout = 240_000) fun reviewedSummaryIsInsertedOnlyWhenApplied() = runBlocking {
        withMock { chat, repo, id ->
            sendAndAwait(id, "first", 2)
            chat.startCompression(id, CompressRequest(review = true), CompressOrigin.APP)
            awaitReply(id) { chat.currentCompressState(id)?.status == CompressStatus.AWAITING_REVIEW }
            val pending = chat.currentCompressState(id)!!
            assertTrue(pending.reviewSummary.orEmpty().contains("summary ready"))
            assertEquals("still holds the conversation", 2, repo.getConversationById(id)!!.currentMessages.size)
            assertTrue(chat.resolveCompressionReview(id, null))
            withTimeout(30_000) { while (chat.currentCompressState(id)?.status == CompressStatus.AWAITING_REVIEW) delay(100) }
            assertEquals(CompressStatus.CANCELLED, chat.currentCompressState(id)?.status)
            assertEquals(2, repo.getConversationById(id)!!.currentMessages.size)

            chat.startCompression(id, CompressRequest(review = true, templateId = "roleplay"), CompressOrigin.APP)
            awaitReply(id) { chat.currentCompressState(id)?.status == CompressStatus.AWAITING_REVIEW }
            assertTrue(chat.resolveCompressionReview(id, "EDITED SUMMARY"))
            awaitReply(id, 30_000) { chat.currentCompressState(id)?.status == CompressStatus.SUCCEEDED }
            val saved = repo.getConversationById(id)!!.currentMessages
            assertEquals(3, saved.size)
            assertTrue(saved[2].isContextCheckpoint)
            assertEquals("EDITED SUMMARY", saved[2].toText())
            assertFalse("nothing left to resolve", chat.resolveCompressionReview(id, "again"))
        }
    }

    /**
     * Automatic mode: a reply that overflows the context window (HTTP 400 context_length_exceeded) is
     * compressed and regenerated once; the mock accepts the request once it carries the summary.
     */
    @Test(timeout = 240_000) fun overflowedReplyIsCompressedAndRetriedOnce() = runBlocking {
        withMock(CompressionConfig(mode = AutoCompressMode.AUTO)) { chat, repo, id ->
            sendAndAwait(id, "first", 2)
            chat.sendMessage(id, listOf(UIMessagePart.Text("[[overflow]] second")))
            // The first HTTP 400 is expected. Compression is scheduled after that job exits.
            val result = withTimeout(60_000) {
                chat.compressStateFlow(id).first { it != null && it.status != CompressStatus.RUNNING }
            }
            assertEquals(result?.errorMessage, CompressStatus.SUCCEEDED, result?.status)
            val saved = awaitSaved(repo, id, 5)
            assertTrue(saved[2].isContextCheckpoint)
            assertTrue(saved[2].toText(), saved[2].toText().contains("summary ready (1 user / 1 assistant messages)"))
            assertTrue(saved[3].toText().contains("[[overflow]] second"))
            assertTrue(saved[4].toText(), saved[4].toText().contains("second"))
        }
    }

    @Test(timeout = 240_000) fun manualCarryOriginalsEditsCopyExcludesSlotAndLeavesOriginalUntouched() = runBlocking {
        withMock { chat, repo, id ->
            sendAndAwait(id, "turn 1", 2)
            sendAndAwait(id, "turn 2", 4)
            sendAndAwait(id, "turn 3", 6)
            val nodes = checkNotNull(repo.getConversationById(id)).messageNodes
            val n2 = nodes[2].id
            val n3 = nodes[4].id
            chat.startCompression(
                id,
                CompressRequest(
                    keepRecent = 0,
                    carryMode = CarryOriginalsMode.RECENT,
                    carryCount = 2,
                    carryIncludeReplies = true,
                    carryExcludedNodeIds = setOf(n3),
                    carryEdits = mapOf(n2 to CarriedOriginalEdit(userText = "EDITED TURN 2")),
                ),
                CompressOrigin.APP,
            )
            withTimeout(60_000) { while (chat.currentCompressState(id)?.status == CompressStatus.RUNNING) delay(100) }
            val state = chat.currentCompressState(id)!!
            assertEquals("compress failed: $state", CompressStatus.SUCCEEDED, state.status)
            assertEquals(1, state.carriedCount)
            assertEquals(1, state.requestCount)
            assertFalse(state.chunked)
            assertFalse(state.cacheBypassed)

            val saved = checkNotNull(repo.getConversationById(id))
            val cp = saved.currentMessages.last()
            assertTrue(cp.isContextCheckpoint)
            val body = cp.toText()
            assertTrue(body, body.contains(CARRIED_ORIGINALS_HEADING))
            assertTrue(body, body.contains("### 1. User\nEDITED TURN 2"))
            assertTrue(body, body.contains("### 1. Assistant"))
            assertTrue(body, body.contains("turn 2"))
            assertEquals("turn 2", saved.messageNodes[2].currentMessage.toText())
        }
    }

    @Test(timeout = 240_000) fun fromOriginalResummarizesSkippingEarlierCheckpointsWhileKeepingHistory() = runBlocking {
        withMock { chat, repo, id ->
            sendAndAwait(id, "first", 2)
            sendAndAwait(id, "second", 4)
            chat.startCompression(id, CompressRequest(keepRecent = 0), CompressOrigin.APP)
            awaitReply(id) { chat.currentCompressState(id)?.status == CompressStatus.SUCCEEDED }
            sendAndAwait(id, "after cp", 7)

            chat.startCompression(
                id,
                CompressRequest(
                    fromOriginal = true,
                    carryMode = CarryOriginalsMode.RECENT,
                    carryCount = 1,
                    carryIncludeReplies = false,
                ),
                CompressOrigin.APP,
            )
            withTimeout(60_000) { while (chat.currentCompressState(id)?.status == CompressStatus.RUNNING) delay(100) }
            val state = chat.currentCompressState(id)!!
            assertEquals("compress failed: $state", CompressStatus.SUCCEEDED, state.status)
            assertTrue(state.fromOriginal)
            assertTrue(state.cacheBypassed)
            assertEquals(1, state.carriedCount)

            val saved = checkNotNull(repo.getConversationById(id)).currentMessages
            assertEquals(8, saved.size)
            assertTrue(saved[4].isContextCheckpoint)
            assertTrue(saved[7].isContextCheckpoint)
            val body = saved[7].toText()
            assertTrue(body, body.contains("chunked summary ready (6 msgs, prev=no)"))
            assertTrue(body, body.contains("### 1. User\nafter cp"))
        }
    }

    @Test(timeout = 240_000) fun singlePassOverflowFallsBackToStandaloneChunkedCompression() = runBlocking {
        withMock(CompressionConfig(maxChunkRequests = 8)) { chat, repo, id ->
            sendAndAwait(id, "[[compress:chunk_overflow]] one", 2)
            sendAndAwait(id, "two", 4)
            sendAndAwait(id, "three", 6)
            chat.startCompression(id, CompressRequest(keepRecent = 0, carryMode = CarryOriginalsMode.OFF), CompressOrigin.APP)
            withTimeout(60_000) { while (chat.currentCompressState(id)?.status == CompressStatus.RUNNING) delay(100) }
            val state = chat.currentCompressState(id)!!
            assertEquals("compress failed: $state", CompressStatus.SUCCEEDED, state.status)
            assertTrue("expected chunked fallback: $state", state.chunked)
            assertTrue("expected cacheBypassed: $state", state.cacheBypassed)
            assertTrue("expected >= 3 requests: $state", state.requestCount >= 3)
            assertTrue("expected >= 2 chunks: $state", state.completedChunks >= 2)
            assertTrue("expected usage: $state", (state.totalUsage?.totalTokens ?: 0) > 0)

            val cp = checkNotNull(repo.getConversationById(id)).currentMessages.last()
            assertTrue(cp.isContextCheckpoint)
            assertTrue(cp.toText(), cp.toText().contains("chunked summary ready"))
        }
    }

    /** A real chart_display call is validated server-side and shipped to the web as MessageDto.charts. */
    @Test(timeout = 120_000) fun chartDisplayResultIsProjectedForTheWeb() = runBlocking {
        withMock(assistant = Assistant(name = "Chart mock", localTools = listOf(LocalToolOption.ChartDisplay))) { chat, repo, id ->
            chat.sendMessage(id, listOf(UIMessagePart.Text("draw it [[script:chart_line]]")))
            awaitReply(id, 90_000) {
                val parts = repo.getConversationById(id)?.currentMessages?.flatMap { it.parts }.orEmpty()
                parts.any { it is UIMessagePart.Text && it.text.contains("chart shown") }
            }
            val message = checkNotNull(repo.getConversationById(id)).currentMessages
                .first { message -> message.parts.any { it is UIMessagePart.Tool && it.toolName == "chart_display" } }
            val toolIndex = message.parts.indexOfFirst { it is UIMessagePart.Tool && it.toolName == "chart_display" }
            val chart = checkNotNull(message.toDto().charts) { "no chart projected: ${message.parts}" }.single()
            assertEquals(toolIndex, chart.partIndex)
            assertEquals("line", chart.spec.style)
            assertEquals("E2E chart", chart.spec.title)
            assertEquals(listOf("a", "b", "c"), chart.spec.xAxis.data)
            assertEquals(listOf(1.0, 2.5, 3.0), chart.spec.series.single().values)
        }
    }

    @Test(timeout = 240_000) fun clearContextTruncatesWithoutSendingEmptyUserAndRecordsUndo() = runBlocking {
        withMock { chat, repo, id ->
            sendAndAwait(id, "PRE_CLEAR_UNIQUE_TOKEN", 2)
            val record = chat.clearContext(id)
            assertTrue(record.isClear)
            assertEquals(ContextCheckpointKind.CLEAR, record.meta?.kind)

            val (records, canClear) = chat.contextRecordsSnapshot(id)
            assertEquals(1, records.size)
            assertEquals(record.nodeId, records[0].nodeId)
            assertTrue(records[0].isClear)
            assertFalse(canClear)

            sendAndAwait(id, "after clear msg", 5)
            val saved = checkNotNull(repo.getConversationById(id)).currentMessages
            assertEquals(5, saved.size)
            assertTrue(saved[2].isClearContextCheckpoint)
            assertTrue(saved[4].toText(), saved[4].toText().contains("after clear msg"))
            assertFalse(saved[4].toText(), saved[4].toText().contains("PRE_CLEAR_UNIQUE_TOKEN"))

            val clearedBreakdown = chat.contextUsageBreakdown(id)
            assertFalse(clearedBreakdown.hasActiveCheckpoint)
            assertEquals(0, clearedBreakdown.historyCheckpointTokens)
            assertEquals(2, clearedBreakdown.historyMessageCount)

            val removed = chat.revokeCheckpoints(id, record.nodeId, cascadeLater = false)
            assertEquals(listOf(record.nodeId), removed)
            assertTrue(chat.contextRecords(id).isEmpty())
            assertEquals(4, checkNotNull(repo.getConversationById(id)).currentMessages.size)
        }
    }

    private suspend fun awaitDisplay(chat: ChatService, id: Uuid, expected: Set<Uuid>) {
        val ids = expected.mapTo(hashSetOf()) { it.toString() }
        val shown = withTimeoutOrNull(20_000) { chat.getContextDisplayFlow(id).first { it.collapsed == ids } }
        assertEquals("collapsed messages", ids, shown?.collapsed ?: chat.getContextDisplayFlow(id).value.collapsed)
    }

    /** The edit is accepted in the second request. The page may only follow once the whole turn is over. */
    @Test(timeout = 240_000) fun contextDisplayFollowsOnlyWhenTheTurnEnds() = runBlocking {
        withMock(assistant = Assistant(name = "Local mock", localTools = listOf(LocalToolOption.ManageContext))) { chat, repo, id ->
            sendAndAwait(id, "FOLD_A question", 2)
            sendAndAwait(id, "FOLD_B question", 4)
            sendAndAwait(id, "FOLD_C question", 6)
            val originals = chat.getConversationFlow(id).value.currentMessages
            assertTrue(chat.getContextDisplayFlow(id).value.isEmpty)
            suspend fun start(name: String, regenerate: Boolean = false) {
                val before = chat.getConversationFlow(id).value.currentMessages.size
                chat.sendMessage(id, listOf(UIMessagePart.Text("please tidy [[script:$name]]")), answer = !regenerate)
                if (regenerate) {
                    withTimeout(20_000) { chat.getConversationFlow(id).first { it.currentMessages.size == before + 1 } }
                    awaitReply(id) { chat.getGenerationJobStateFlow(id).first() == null }
                    chat.regenerateAtMessage(id, chat.getConversationFlow(id).value.currentMessages.last())
                }
                withTimeout(60_000) {
                    chat.getConversationFlow(id).first {
                        it.currentMessages.size == before + 2 && it.currentMessages.last().toText().contains("streaming")
                    }
                }
            }

            // Finished normally.
            start("context_fold_a")
            assertTrue("no change while streaming", chat.getContextDisplayFlow(id).value.isEmpty)
            assertTrue(chat.getGenerationJobStateFlow(id).first() != null)
            awaitReply(id) { chat.getGenerationJobStateFlow(id).first() == null }
            awaitDisplay(chat, id, originals.take(2).mapTo(hashSetOf()) { it.id })

            // Stopped by the user. Stopping a reply started by sendMessage aborts ART in debug builds on the
            // x86_64 API 36 emulator, with or without this feature, so this one starts as a regenerated reply.
            start("context_fold_b", regenerate = true)
            assertEquals(2, chat.getContextDisplayFlow(id).value.collapsed.size)
            chat.stopGeneration(id)
            awaitDisplay(chat, id, originals.take(4).mapTo(hashSetOf()) { it.id })

            // Failed after the edit was accepted.
            chat.sendMessage(id, listOf(UIMessagePart.Text("please tidy [[script:context_fold_c_fail]]")))
            withTimeout(60_000) { while (chat.errors.value.none { it.conversationId == id }) delay(100) }
            awaitDisplay(chat, id, originals.mapTo(hashSetOf()) { it.id })
            chat.clearConversationErrors(id)
            assertEquals("the chat itself is untouched", originals.map { it.id to it.toText() },
                checkNotNull(repo.getConversationById(id)).currentMessages.take(6).map { it.id to it.toText() })

            // Turning the setting off shows the originals, and the edit keeps being sent.
            fun follow(on: Boolean) = settings.settingsFlow.value.assistantId.let { current ->
                runBlocking { settings.update { s -> s.copy(assistants = s.assistants.map { if (it.id == current) it.copy(followContextEdits = on) else it }) } }
            }
            follow(false)
            awaitDisplay(chat, id, emptySet())
            val sent = probeContext(chat, id)
            assertFalse(sent, "FOLD_A" in sent || "FOLD_B" in sent || "FOLD_C" in sent)
            follow(true)
            withTimeout(20_000) { chat.getContextDisplayFlow(id).first { it.collapsed.size >= 6 } }
        }
    }

    /** Sends a turn whose reply lists what the mock model was sent. */
    private suspend fun probeContext(chat: ChatService, id: Uuid): String {
        val before = chat.getConversationFlow(id).value.currentMessages.size
        chat.sendMessage(id, listOf(UIMessagePart.Text("[[probe:context]]")))
        awaitReply(id) {
            val messages = chat.getConversationFlow(id).value.currentMessages
            chat.getGenerationJobStateFlow(id).first() == null && messages.size == before + 2 &&
                messages.last().toText().startsWith("context:")
        }
        return chat.getConversationFlow(id).value.currentMessages.last().toText()
    }

    @Test(timeout = 300_000) fun contextDisplayBelongsToEachVersionAndSurvivesCompression() = runBlocking {
        withMock(assistant = Assistant(name = "Local mock", localTools = listOf(LocalToolOption.ManageContext))) { chat, _, id ->
            suspend fun settled() = awaitReply(id) { chat.getGenerationJobStateFlow(id).first() == null }
            sendAndAwait(id, "FOLD_A question", 2)
            sendAndAwait(id, "FOLD_B question", 4)
            val originals = chat.getConversationFlow(id).value.currentMessages
            val folded = originals.take(2).mapTo(hashSetOf()) { it.id }
            sendAndAwait(id, "please tidy [[script:context_fold_a]]", 6)
            val tidied = chat.getConversationFlow(id).value.currentMessages.last().id
            awaitDisplay(chat, id, folded)

            // A new version of the question is not covered by the edit, for the page and for the model.
            val asked = chat.getConversationFlow(id).value.messageNodes[4]
            chat.editMessage(id, asked.currentMessage.id, listOf(UIMessagePart.Text("other question [[probe:context]]")))
            awaitDisplay(chat, id, emptySet())
            val edited = chat.getConversationFlow(id).value.messageNodes[4]
            assertEquals(asked.id, edited.id)
            chat.regenerateAtMessage(id, edited.currentMessage)
            awaitReply(id) {
                chat.getGenerationJobStateFlow(id).first() == null &&
                    chat.getConversationFlow(id).value.currentMessages.last().toText().startsWith("context:")
            }
            assertTrue("FOLD_A" in chat.getConversationFlow(id).value.currentMessages.last().toText())
            awaitDisplay(chat, id, emptySet())

            // The old question alone still has the new answer below it, which never folded anything.
            val versions = chat.getConversationFlow(id).value.messageNodes[4]
            chat.selectMessageNode(id, versions.id, versions.messages.indexOfFirst { it.id == asked.currentMessage.id })
            settled()
            val answers = chat.getConversationFlow(id).value.messageNodes[5]
            assertTrue(answers.currentMessage.toText().startsWith("context:"))
            delay(1_000)
            awaitDisplay(chat, id, emptySet())
            // With the answer that made the edit selected again, both follow it again.
            chat.selectMessageNode(id, answers.id, answers.messages.indexOfFirst { it.id == tidied })
            settled()
            awaitDisplay(chat, id, folded)
            val sent = probeContext(chat, id)
            assertTrue(sent, "FOLD_A" !in sent && "FOLD_B" in sent)

            // Compression voids the edit, but the page before the summary stays as it was.
            chat.startCompression(id, CompressRequest(), CompressOrigin.APP)
            withTimeout(60_000) { while (chat.currentCompressState(id)?.status == CompressStatus.RUNNING) delay(100) }
            assertEquals(chat.currentCompressState(id)?.errorMessage, CompressStatus.SUCCEEDED, chat.currentCompressState(id)?.status)
            delay(1_000)
            awaitDisplay(chat, id, folded)
            val memory = chat.getFreehandMemorySummary(id)
            assertFalse(memory.active)
            assertTrue(memory.retainedDisplay)
            probeContext(chat, id)
            awaitDisplay(chat, id, folded)
            chat.restoreFreehandOriginalMemory(id)
            awaitDisplay(chat, id, emptySet())
        }
    }

    private fun workingCopy(id: Uuid) =
        File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "freehand-memory/chat/$id.json")

    private fun hasWorkingCopy(id: Uuid) = workingCopy(id).takeIf { it.isFile }
        ?.let { Json.parseToJsonElement(it.readText()).jsonObject["current"] is JsonObject } == true

    /** Whoever sees the new version must already find the working copy that belongs to it. */
    @Test(timeout = 300_000) fun theWorkingCopyIsReadyBeforeTheNewVersionIsVisible() = runBlocking {
        withMock(assistant = Assistant(name = "Local mock", localTools = listOf(LocalToolOption.ManageContext))) { chat, _, id ->
            sendAndAwait(id, "FOLD_A question", 2)
            val folded = chat.getConversationFlow(id).value.currentMessages.mapTo(hashSetOf()) { it.id }
            sendAndAwait(id, "please tidy [[script:context_fold_a]]", 4)
            val asked = chat.getConversationFlow(id).value.messageNodes[2]
            val tidied = chat.getConversationFlow(id).value.currentMessages.last().id
            awaitDisplay(chat, id, folded)
            chat.editMessage(id, asked.currentMessage.id, listOf(UIMessagePart.Text("other question [[probe:context]]")))
            val edited = chat.getConversationFlow(id).value.messageNodes[2].currentMessage
            chat.regenerateAtMessage(id, edited)
            awaitReply(id) {
                chat.getGenerationJobStateFlow(id).first() == null &&
                    chat.getConversationFlow(id).value.currentMessages.last().toText().startsWith("context:")
            }
            val probed = chat.getConversationFlow(id).value.currentMessages.last().id

            // Runs inside the state update itself, before any other reader can get at the new version.
            val seen = ConcurrentLinkedQueue<Pair<List<Uuid>, Boolean>>()
            val watch = launch(Dispatchers.Unconfined) {
                chat.getConversationFlow(id).collect { now -> seen += now.currentMessages.drop(2).map { it.id } to hasWorkingCopy(id) }
            }
            try {
                suspend fun select(node: Int, message: Uuid) {
                    val current = chat.getConversationFlow(id).value.messageNodes[node]
                    chat.selectMessageNode(id, current.id, current.messages.indexOfFirst { it.id == message })
                    awaitReply(id) { chat.getGenerationJobStateFlow(id).first() == null }
                }
                fun firstSeen(question: Uuid, answer: Uuid) = seen.firstOrNull { it.first == listOf(question, answer) }?.second
                select(2, asked.currentMessage.id)
                val answers = chat.getConversationFlow(id).value.messageNodes[3]
                if (answers.currentMessage.id != tidied) select(3, tidied)
                assertEquals("its own edit is back", true, firstSeen(asked.currentMessage.id, tidied))
                awaitDisplay(chat, id, folded)
                seen.clear()
                select(3, probed)
                assertEquals("another answer", false, firstSeen(asked.currentMessage.id, probed))
                awaitDisplay(chat, id, emptySet())
                select(3, tidied)
                seen.clear()
                select(2, edited.id)
                assertTrue(seen.toString(), seen.any { it.first.first() == edited.id })
                assertTrue("another question: $seen", seen.filter { it.first.first() == edited.id }.none { it.second })
            } finally {
                watch.cancel()
            }
        }
    }

    @Test(timeout = 240_000) fun restoringTheOriginalsWaitsForARunningVersionSwitch() = runBlocking {
        withMock(assistant = Assistant(name = "Local mock", localTools = listOf(LocalToolOption.ManageContext))) { chat, _, id ->
            sendAndAwait(id, "FOLD_A question", 2)
            sendAndAwait(id, "please tidy [[script:context_fold_a]]", 4)
            sendAndAwait(id, "last", 6)
            val last = chat.getConversationFlow(id).value.currentMessages.last()
            var early = false
            val watch = launch(Dispatchers.Unconfined) {
                chat.getConversationFlow(id).first { now -> now.currentMessages.none { it.id == last.id } }
                // Still inside the write lock of the deletion.
                val restore = async(Dispatchers.IO) { chat.restoreFreehandOriginalMemory(id) }
                Thread.sleep(2_000)
                early = restore.isCompleted
            }
            chat.deleteMessage(id, last)
            watch.join()
            assertFalse("restored in the middle of the change", early)
            assertFalse(workingCopy(id).exists())
        }
    }

    @Test(timeout = 240_000) fun aBrokenWorkingCopyShowsTheOriginalsAndKeepsThePageUpdating() = runBlocking {
        withMock(assistant = Assistant(name = "Local mock", localTools = listOf(LocalToolOption.ManageContext))) { chat, _, id ->
            sendAndAwait(id, "FOLD_A question", 2)
            val folded = chat.getConversationFlow(id).value.currentMessages.mapTo(hashSetOf()) { it.id }
            sendAndAwait(id, "FOLD_B question", 4)
            sendAndAwait(id, "please tidy [[script:context_fold_a]]", 6)
            awaitDisplay(chat, id, folded)
            val file = workingCopy(id)
            val good = file.readText()
            val state = Json.parseToJsonElement(good).jsonObject
            val current = JsonObject(state.getValue("current").jsonObject + ("origins" to JsonArray(listOf(JsonArray(emptyList())))))
            file.writeText(JsonObject(state + ("current" to current)).toString())
            assertTrue(chat.contextDisplaySnapshot(chat.getConversationFlow(id).value, settings.settingsFlow.value).isEmpty)

            suspend fun follow(on: Boolean) {
                val owner = settings.settingsFlow.value.assistantId
                settings.update { s -> s.copy(assistants = s.assistants.map { if (it.id == owner) it.copy(followContextEdits = on) else it }) }
            }
            follow(false)
            awaitDisplay(chat, id, emptySet())
            follow(true)
            delay(1_000)
            awaitDisplay(chat, id, emptySet())
            file.writeText(good)
            follow(false)
            delay(500)
            follow(true)
            awaitDisplay(chat, id, folded)
        }
    }

    @Test(timeout = 240_000) fun compressToNewConversationLeavesOriginalUntouchedAndBreakdownWorks() = runBlocking {
        withMock { chat, repo, id ->
            sendAndAwait(id, "turn-one", 2)
            sendAndAwait(id, "turn-two", 4)
            sendAndAwait(id, "turn-three", 6)

            chat.startCompression(
                id,
                CompressRequest(keepRecent = 2, createNewConversation = true),
                CompressOrigin.APP,
            )
            awaitReply(id) { chat.currentCompressState(id)?.status == CompressStatus.SUCCEEDED }
            val targetId = chat.currentCompressState(id)?.targetConversationId
            assertTrue("targetConversationId should differ from source: $targetId", targetId != null && targetId != id)

            val sourceMessages = checkNotNull(repo.getConversationById(id)).currentMessages
            assertEquals(6, sourceMessages.size)
            assertTrue(sourceMessages.none { it.isContextCheckpoint })

            val targetMessages = checkNotNull(repo.getConversationById(targetId!!)).currentMessages
            assertEquals(3, targetMessages.size)
            assertTrue(targetMessages[0].isContextCheckpoint)
            assertEquals(ContextCheckpointKind.MANUAL, targetMessages[0].checkpointMeta?.kind)
            assertEquals("turn-three", targetMessages[1].toText())
            assertEquals(MessageRole.ASSISTANT, targetMessages[2].role)

            val withDraft = chat.contextUsageBreakdown(targetId, listOf(UIMessagePart.Text("draft check payload")))
            assertFalse(withDraft.totalExact)
            assertEquals(null, withDraft.reportedContextTokens)
            assertTrue(withDraft.draftTokens > 0)
            assertTrue(withDraft.historyCheckpointTokens > 0)
            assertTrue(withDraft.historyMessagesTokens > 0)
            assertEquals(2, withDraft.historyMessageCount)
            assertTrue(withDraft.hasActiveCheckpoint)
            assertEquals(withDraft.estimatedTotalTokens, withDraft.totalTokens)

            chat.addConversationReference(targetId)
            try {
                chat.initializeConversation(targetId)
                val target = chat.getConversationFlow(targetId).value
                assertEquals(chat.getConversationFlow(id).value.assistantId, target.assistantId)
                assertEquals(null, target.cliSession)
                sendAndAwait(targetId, "turn-four", 5)

                val noDraftAfter = chat.contextUsageBreakdown(targetId)
                assertEquals(0, noDraftAfter.draftTokens)
                val reported = checkNotNull(noDraftAfter.reportedContextTokens)
                assertTrue(reported > 0)
                assertTrue(noDraftAfter.totalExact)
                assertEquals(reported, noDraftAfter.totalTokens)

                val withDraftAfter = chat.contextUsageBreakdown(targetId, listOf(UIMessagePart.Text("draft after reply")))
                assertFalse(withDraftAfter.totalExact)
                assertTrue(withDraftAfter.draftTokens > 0)
                assertEquals(reported + withDraftAfter.draftTokens, withDraftAfter.totalTokens)
            } finally {
                chat.removeConversationReference(targetId)
            }
        }
    }
}

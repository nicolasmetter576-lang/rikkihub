package me.rerere.rikkihub.data.freehand

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.util.HttpException
import me.rerere.ai.core.ToolProgressException
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.*
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.ai.tavern.TurnPreparation
import me.rerere.rikkihub.data.ai.tavern.TurnRequest
import me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot
import me.rerere.rikkihub.data.ai.tools.WorkspaceGateToolRunner
import me.rerere.rikkihub.data.ai.tools.createWorkspaceToolSnapshot
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDaoUpdateTest.FakeWorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.workspace.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import javax.crypto.spec.SecretKeySpec
import kotlin.uuid.Uuid

class FreehandExecutionTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dao = FakeWorkspaceDAO()
    private val id = Uuid.random()
    private val row = WorkspaceEntity(id.toString(), "local", "local", WorkspaceShellStatus.READY.name, 1, 2, freehand = true)
    private val assistant = Assistant(workspaceId = id, enableMemory = true, enableWebSearch = true,
        promptPreset = AssistantPresets.withSystemPrompt("my assistant"))
    private val conversation = Conversation(assistantId = assistant.id, messageNodes = emptyList())
    private val model = testChatModel().copy(contextLength = 200_000, tools = setOf(BuiltInTools.Search, BuiltInTools.UrlContext))
    private val starts = mutableListOf<WorkspaceSubprocessRequest>()
    private val intents = mutableListOf<UIMessagePart.Tool>()
    private lateinit var manager: WorkspaceManager
    private lateinit var repo: WorkspaceRepository
    private lateinit var runtime: FreehandBashExecutor
    private lateinit var settingsStore: SettingsStore
    private val messages = listOf(UIMessage.user("old"), UIMessage.assistant("history"), UIMessage.user("do work"))

    @Before fun setup() = runBlocking {
        manager = WorkspaceManager(tmp.newFolder())
        manager.ensureWorkspace(row.root)
        for (name in listOf("sh", "bash")) {
            File(manager.linuxDir(row.root), "bin/$name").apply {
                parentFile!!.mkdirs()
                writeText("fixture")
                setExecutable(true)
            }
        }
        val backend = object : WorkspaceBackend by LocalWorkspaceBackend(manager, RootfsInstaller(manager), tmp.root, null) {
            override fun openSubprocess(root: String, request: WorkspaceSubprocessRequest): WorkspaceSubprocess {
                check(intents.last().startedAt != null && intents.last().metadata!!.containsKey("freehand_execution_id"))
                starts += request
                val dir = File(manager.filesDir(root), request.cwd!!.removePrefix("/workspace").trimStart('/'))
                val process = ProcessBuilder(request.command).directory(dir)
                process.environment()["FREEHAND_DIR"] = request.extraBinds.single().source.path
                return WorkspaceSubprocess(process.start())
            }
        }
        dao.insert(row)
        settingsStore = SettingsStore.forTesting(
            PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "settings.preferences_pb") },
            MutationRuntime(File(tmp.root, "mutation"), File(tmp.root, "restore.marker")), scope,
        )
        // 用量说明默认打开，这里关掉，让其余用例只看各自的回执。
        settingsStore.update { it.copy(toolExecution = it.toolExecution.copy(freehandContextUsage = false)) }
        repo = WorkspaceRepository(dao, backend, settingsStore)
        runtime = create()
        runtime.preflight()
        runtime.project(messages, "bash")
        runtime.beginBatch(messages, "bash")
    }

    private suspend fun create(chat: Conversation = conversation, chosen: Model = model, ws: WorkspaceEntity = row) =
        FreehandBashExecutor.create(tmp.root, tmp.root, repo, ws, chat, chosen, assistant)

    private suspend fun execute(
        command: String, seconds: Int = 120, failCheckpoint: Boolean = false, owner: FreehandBashExecutor = runtime,
    ): JsonObject {
        val args = buildJsonObject { put("command", command); put("timeout_s", seconds) }
        val call = UIMessagePart.Tool(Uuid.random().toString(), "bash", args.toString())
        val ctx = ToolExecutionContext(call.toolCallId, {}, persistCheckpointCallback = { mutate ->
            if (failCheckpoint) error("disk full")
            intents += mutate(call)
        })
        val tool = createWorkspaceToolSnapshot(row, repo, loadWorkspace = repo::getById,
            toolRunner = WorkspaceGateToolRunner(repo.runtimeGate)).tools.single()
        val result = withContext(owner) { tool.executeWithContext!!(args, ctx) }.single() as UIMessagePart.Text
        return Json.parseToJsonElement(result.text).jsonObject
    }

    @After fun cleanup() {
        if (::runtime.isInitialized) runBlocking { runtime.close() }
        scope.cancel()
    }

    @Test fun modelCommandAndDirectoryAreCheckedBeforeInference() = runBlocking {
        assertTrue(runCatching { create(chosen = Model()).preflight() }.isFailure)
        assertTrue(runCatching { create(ws = row.copy(toolEnablement = """{"workspace_shell":false}""")).preflight() }.isFailure)
        assertTrue(runCatching { create(conversation.copy(workspaceCwd = "gone")).preflight() }.isFailure)
        assertTrue(repo.freehandCommandAvailable(row, "/workspace", null))
        File(manager.linuxDir(row.root), "bin/bash").delete()
        assertFalse(repo.freehandCommandAvailable(row, "/workspace", null))
        assertTrue(runCatching { runtime.preflight() }.exceptionOrNull()!!.message!!.contains("Bash"))
        File(manager.linuxDir(row.root), "bin/sh").delete()
        assertTrue(runCatching { runtime.preflight() }.exceptionOrNull()!!.message!!.contains("Linux"))
        assertTrue(starts.isEmpty())
    }

    @Test fun distinctProcessesShareFilesAndBatchTranscriptButNoShellState() = runBlocking {
        val first = execute("""read x || printf 'eof'; echo hello > data; export PRIVATE=1; cd /; sed -i 's/history/short/' "${'$'}FREEHAND_DIR/transcript.json"; exit 9""")
        assertEquals("9", first["exit_code"].toString())
        assertEquals("eof", first["stdout"]!!.jsonPrimitive.content)
        val second = execute("""cat data; printf '%s' "${'$'}{PRIVATE-unset}"; grep -q short "${'$'}FREEHAND_DIR/transcript.json"""")
        assertEquals("hello\nunset", second["stdout"]!!.jsonPrimitive.content)
        assertEquals("0", second["exit_code"].toString())
        assertTrue(runtime.finishBatch(2) is FreehandEditLoaded)
        assertEquals("short", runtime.store.project(messages)[1].toText())
        assertEquals("history", messages[1].toText())
        assertEquals(2, starts.size)
        assertTrue(starts.all { it.mounts.exposedTargets.isEmpty() && it.extraBinds.single().target == "/.freehand" })
        assertEquals(2, intents.map { it.metadata!!["freehand_execution_id"] }.distinct().size)
    }

    @Test fun aLargePriorTurnCannotBlockTheCommandOrLoseAnyReceiptsAfterEditingAndReopening() = runBlocking {
        val old = UIMessage.user("a".repeat(8_500_000) + "🎯旧稿末行")
        val receipts = listOf(
            UIMessagePart.Tool("1", "bash", """{"command":"true"}""", listOf(UIMessagePart.Text("first"))),
            UIMessagePart.Tool("1", "coordinate", """{"action":"ask"}""", listOf(UIMessagePart.Text("second"))),
        )
        val input = listOf(old, messages[1].copy(parts = messages[1].parts + receipts), messages.last())
        runtime.project(input, "bash")
        runtime.beginBatch(input, "bash")
        assertEquals("hello", execute("printf hello")["stdout"]!!.jsonPrimitive.content)
        assertNull(runtime.finishBatch(1))
        assertFalse(runtime.store.summary(input).active)
        runtime.beginBatch(input, "bash")
        val edited = execute("""sed -i 's/history/short/' "${'$'}FREEHAND_DIR/transcript.json"; printf after""")
        assertEquals("after", edited["stdout"]!!.jsonPrimitive.content)
        assertTrue(runtime.finishBatch(1) is FreehandEditLoaded)
        runtime.store.accept()
        val restored = create().store.project(input)
        assertTrue(restored.first() == old)
        assertEquals(UIMessagePart.Text("short"), restored[1].parts.first())
        assertEquals(receipts, restored[1].getTools())
        assertEquals(messages.last(), restored.last())
        assertEquals(2, starts.size)
        assertEquals(2, intents.size)
    }

    @Test fun uploadedTextIncludesTheWholeSourceRegardlessOfByteCountAndKeepsTheUploadPrivate() = runBlocking {
        for (length in listOf(70_000, 8_500_000)) {
            val file = tmp.newFile("chapter-$length.txt")
            val text = "正文🌕".repeat(length / 10) + "END"
            file.writeText(text)
            val document = UIMessagePart.Document(file.toURI().toString(), file.name, "text/plain")
            val raw = listOf(UIMessage(role = MessageRole.USER, parts = listOf(document)))
            val result = runtime.project(raw, "bash").single().parts.single() as UIMessagePart.Text
            assertTrue("length=$length", result.text.endsWith(text))
            assertFalse(result.text.contains(tmp.root.absolutePath))
        }
    }

    @Test fun parallelWorkersEditOnlyTheirOwnTranscriptAndReuseItOnResume() = runBlocking {
        suspend fun worker(id: String) = FreehandBashExecutor.create(
            tmp.root, tmp.root, repo, row, conversation, model, assistant, workerId = id, role = "expert:$id",
        ).also {
            it.project(messages, "bash")
            it.beginBatch(messages, "bash")
        }
        val left = worker("left")
        val right = worker("right")
        val workers = mapOf("left" to left, "right" to right)
        try {
            workers.map { (name, worker) ->
                async {
                    val result = execute(
                        """sed -i 's/history/$name/' "${'$'}FREEHAND_DIR/transcript.json"; echo $name > $name; printf 'x%.0s' {1..18000}""",
                        owner = worker,
                    )
                    assertEquals("0", result["exit_code"].toString())
                    assertTrue(worker.finishBatch(1) is FreehandEditLoaded)
                    assertEquals(name, worker.store.project(messages)[1].toText())
                    val path = result.getValue("stdout_path").jsonPrimitive.content.removePrefix("/.freehand/")
                    assertTrue(File(worker.store.exchange, path).isFile)
                    assertFalse(File(runtime.store.exchange, path).exists())
                }
            }.awaitAll()
            assertEquals(1, starts.map { it.cwd }.distinct().size)
            assertEquals(2, starts.map { it.extraBinds.single().source }.distinct().size)
            assertEquals("history", runtime.store.project(messages)[1].toText())
            assertTrue(left.close())
            assertTrue(File(right.store.exchange, "transcript.json").isFile)
            val reopened = worker("left")
            try {
                assertEquals("left", reopened.store.project(messages)[1].toText())
                assertEquals("left\nright\n", execute("cat left right", owner = reopened)["stdout"]!!.jsonPrimitive.content)
            } finally {
                reopened.close()
            }
        } finally {
            left.close()
            right.close()
        }
    }

    @Test fun failedCheckpointStartsNothingAndExpiredApprovalCannotLaunch() = runBlocking {
        assertTrue(runCatching { execute("touch ran", failCheckpoint = true) }.exceptionOrNull() is ToolProgressException)
        assertTrue(starts.isEmpty())
        val call = createWorkspaceToolSnapshot(row, repo, loadWorkspace = repo::getById,
            toolRunner = WorkspaceGateToolRunner(repo.runtimeGate)).tools.single()
        repo.setToolEnablement(row.id, "bash", false)
        val result = withContext(runtime) { call.executeWithContext!!(
            buildJsonObject { put("command", "touch ran") }, ToolExecutionContext("old", {}),
        ) }
        assertTrue((result.single() as UIMessagePart.Text).text.contains("unavailable"))
        assertTrue(starts.isEmpty())
    }

    @Test fun queuedWriterLosesAuthorizationBeforeCheckpoint() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val owner = launch {
            repo.runtimeGate.withWorkspaceWriteAdmission(row.id) {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { execute("echo denied") }
        repo.runtimeGate.withWorkspaceWriteAdmission("other") { repo.setToolEnablement(row.id, "bash", false) }
        assertTrue(intents.isEmpty())
        release.complete(Unit)
        owner.join()
        assertEquals("unavailable", waiting.await()["status"]!!.jsonPrimitive.content)
        assertTrue(starts.isEmpty())
    }

    @Test fun workspaceDocumentsStayAtTheirGuestPathAndNeverExpand() = runBlocking {
        val file = File(manager.filesDir(row.root), "draft.txt").apply { writeText("private-body".repeat(125000)) }
        val document = UIMessagePart.Document(
            "file://${file.path}", file.name, "text/plain", metadata = buildJsonObject { put("workspacePath", "/workspace/draft.txt") },
        )
        val raw = listOf(UIMessage(role = MessageRole.USER, parts = listOf(document)))
        val projected = runtime.project(raw, "bash").single().toText()
        assertTrue(projected.contains("/workspace/draft.txt"))
        assertFalse(projected.contains("private-body"))
        val scope = File(manager.filesDir(row.root), "scope").apply { mkdirs() }
        val confined = create(conversation.copy(workspaceCwd = scope.name, workspaceCwdScoped = true))
        assertTrue(confined.project(raw, "bash").single().toText().contains("授权范围"))
        assertSame(document, raw.single().parts.single())
    }

    @Test fun timeoutAndCancellationDiscardStagedEditsAndReap() = runBlocking {
        val result = execute("""echo '{}' > "${'$'}FREEHAND_DIR/transcript.json"; exec sleep 30""", seconds = 1)
        assertEquals("timeout", result["status"]!!.jsonPrimitive.content)
        assertEquals("unavailable", execute("echo should-not-run")["status"]!!.jsonPrimitive.content)
        assertEquals(1, starts.size)
        assertEquals(FreehandEditDrop.TIMEOUT, runtime.finishBatch(2))
        assertEquals(messages, runtime.store.project(messages))
        assertFalse(repo.hasUnconfirmedFreehandCommand(row.id))
        runtime.beginBatch(messages, "bash")
        val running = launch { execute("exec sleep 30") }
        withTimeout(5000) { while (!repo.hasUnconfirmedFreehandCommand(row.id)) delay(10) }
        running.cancelAndJoin()
        assertFalse(repo.hasUnconfirmedFreehandCommand(row.id))
    }

    @Test fun malformedEditKeepsReceiptsAndGivesNotice() = runBlocking {
        val result = execute("""printf 'complete'; echo 'broken' > "${'$'}FREEHAND_DIR/transcript.json"""")
        assertEquals("complete", result["stdout"]!!.jsonPrimitive.content)
        assertEquals(FreehandEditDrop.INVALID, runtime.finishBatch(1))
        assertEquals(messages, runtime.store.project(messages))
        runtime.beginBatch(messages, "bash")
        execute("""rm "${'$'}FREEHAND_DIR/transcript.json"""")
        assertEquals(FreehandEditDrop.INVALID, runtime.finishBatch(1))
    }

    @Test fun incompleteBatchesExplainOnlyRealEdits() = runBlocking {
        suspend fun batch(expected: Int, vararg commands: String, seconds: Int = 120): FreehandEditResult? {
            runtime.beginBatch(messages, "bash")
            commands.forEach { execute(it, seconds) }
            return runtime.finishBatch(expected)
        }
        val edit = """sed -i 's/history/short/' "${'$'}FREEHAND_DIR/transcript.json""""
        assertNull(batch(1, """cat "${'$'}FREEHAND_DIR/transcript.json" > /dev/null; exec sleep 30""", seconds = 1))
        // One call of the batch was refused before it reached the shell.
        assertEquals(FreehandEditDrop.INCOMPLETE, batch(2, edit))
        assertNull(batch(2, "true"))
        assertNull(batch(1))
        assertEquals("history", runtime.store.project(messages)[1].toText())
        runtime.beginBatch(messages, "bash")
        execute(edit)
        repo.setToolEnablement(row.id, "bash", false)
        assertEquals(FreehandEditDrop.CHANGED, runtime.finishBatch(1))
    }

    private fun toolStep(id: String, command: String, prompt: Int, seconds: Int = 120) = toolStepScript(
        id, "bash", buildJsonObject { put("command", command); put("timeout_s", seconds) }.toString(),
        usage = TokenUsage(promptTokens = prompt, completionTokens = 10, totalTokens = prompt + 10),
    )

    private suspend fun generate(history: List<UIMessage>, vararg steps: ScriptedAttempt): Pair<List<List<UIMessage>>, List<UIMessage>> {
        runtime.close()
        runtime = create()
        val provider = ScriptedProvider(ArrayDeque(steps.toList()))
        val settings = testSettings(model)
        val slice = createWorkspaceToolSnapshot(row, repo, loadWorkspace = repo::getById, toolRunner = WorkspaceGateToolRunner(repo.runtimeGate))
        val tavern = TavernRuntime()
        // Commands issued by the loop are signed with a key from the phone's key store.
        Security.addProvider(KeyStoreProvider)
        try {
            val prepared = TurnPreparation(tavern).prepare(TurnRequest(assistant, settings, model, conversation.id,
                JsonObject(emptyMap()), emptySet(), emptySet(), null, history,
                userName = "user", charName = "assistant", freehandMode = true))
            val chunks = testGenerationLoop(provider, FakeContext(tmp.root)).generateTextObserved(
                settings, model, history, assistant = assistant, turn = prepared, conversationId = conversation.id,
                toolSnapshotProvider = {
                    ChatToolSnapshot(slice.tools, slice.tools.associateBy { it.name }, wirePolicy = slice.wirePolicy)
                },
                persistToolCheckpoint = { saved -> saved.last().getTools().lastOrNull { it.startedAt != null }?.let { intents += it } },
            ).flowOn(runtime).toList()
            return provider.streamMessages to chunks.filterIsInstance<GenerationChunk.Messages>().last().messages
        } finally {
            Security.removeProvider(KeyStoreProvider.name)
            tavern.close()
        }
    }

    private fun List<UIMessage>.everything() = flatMap { message ->
        message.parts.flatMap { if (it is UIMessagePart.Tool) it.output else listOf(it) }
    }.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

    @Test fun droppedEditReachesTheNextRequestAndStaysOutOfTheChat() = runBlocking {
        val edit = """sed -i 's/history/short/' "${'$'}FREEHAND_DIR/transcript.json"; exec sleep 30"""
        val (requests, chat) = generate(messages, toolStep("1", edit, 100, seconds = 1), toolStep("2", "echo later", 200), textStepScript("done"))
        val notice = "Your edit to transcript.json did not take effect because a command in the same reply timed out."
        assertFalse(notice in requests[0].everything())
        assertTrue(requests[1].last().getTools().single().output.last().let { it as UIMessagePart.Text }.text.startsWith(notice))
        // The first receipt keeps the same text, the second command changed nothing and carries no notice.
        assertEquals(requests[1].last().getTools(), requests[2].last().getTools().take(1))
        assertEquals(1, requests[2].last().getTools().last().output.size)
        assertFalse(notice in chat.everything())
        assertTrue(requests.all { it[2].toText() == "history" })
    }

    @Test fun contextUsageIsAppendOnlyAndLeavesNoTraceWhenOff() = runBlocking {
        val history = listOf(messages[0], messages[1].copy(lastUsage = TokenUsage(promptTokens = 50, completionTokens = 5, totalTokens = 55)), messages[2])
        val steps = { arrayOf(
            toolStep("1", "echo one", 100),
            toolStep("2", """cp "${'$'}FREEHAND_DIR/transcript.json" seen.json""", 200),
            textStepScript("done"),
        ) }
        fun note(tokens: Int) = "[Context usage] As of your last reply, the context is $tokens tokens. The model's context window is ${model.contextLength} tokens."
        val (off, _) = generate(history, *steps())
        assertTrue(off.none { "Context usage" in it.everything() })

        settingsStore.update { it.copy(toolExecution = it.toolExecution.copy(freehandContextUsage = true)) }
        val (on, chat) = generate(history, *steps())
        assertEquals("old", on[0][1].toText())
        assertEquals("do work\n\n" + note(55), on[0][3].toText())
        val second = on[1].last().getTools().single()
        val third = on[2].last().getTools()
        assertEquals(note(110), (second.output.last() as UIMessagePart.Text).text)
        assertEquals(note(210), (third.last().output.last() as UIMessagePart.Text).text)
        // Generated system messages get a new id for every request, only what is sent has to stay the same.
        fun sent(request: List<UIMessage>) = request.map { it.role to it.parts }
        assertEquals(sent(on[0]), sent(on[1]).take(on[0].size))
        assertEquals(sent(on[1]).dropLast(1), sent(on[2]).take(on[1].size - 1))
        assertEquals(second.output, third.first().output)
        assertFalse("Context usage" in chat.everything())
        assertFalse("Context usage" in File(manager.filesDir(row.root), "seen.json").readText())

        // Numbers recorded while it was on must not come back once it is off.
        settingsStore.update { it.copy(toolExecution = it.toolExecution.copy(freehandContextUsage = false)) }
        val (again, _) = generate(chat + UIMessage.user("next"), textStepScript("ok"))
        assertFalse("Context usage" in again.single().everything())
    }

    private suspend fun claudeTurn(server: PrefixCheckingClaude, history: List<UIMessage>): Pair<List<UIMessage>, Throwable?> {
        runtime.close()
        runtime = create(chosen = server.model)
        val slice = createWorkspaceToolSnapshot(row, repo, loadWorkspace = repo::getById, toolRunner = WorkspaceGateToolRunner(repo.runtimeGate))
        val tavern = TavernRuntime()
        Security.addProvider(KeyStoreProvider)
        var last = history
        try {
            val prepared = TurnPreparation(tavern).prepare(TurnRequest(assistant, server.settings, server.model, conversation.id,
                JsonObject(emptyMap()), emptySet(), emptySet(), null, history,
                userName = "user", charName = "assistant", freehandMode = true))
            val failure = runCatching {
                server.loop(FakeContext(tmp.root)).generateTextObserved(
                    server.settings, server.model, history, assistant = assistant, turn = prepared, conversationId = conversation.id,
                    toolSnapshotProvider = {
                        ChatToolSnapshot(slice.tools, slice.tools.associateBy { it.name }, wirePolicy = slice.wirePolicy)
                    },
                    persistToolCheckpoint = { saved -> saved.last().getTools().lastOrNull { it.startedAt != null }?.let { intents += it } },
                ).flowOn(runtime).collect { if (it is GenerationChunk.Messages) last = it.messages }
            }.exceptionOrNull()
            return last to failure
        } finally {
            Security.removeProvider(KeyStoreProvider.name)
            tavern.close()
        }
    }

    private fun bash(id: String, command: String) =
        PrefixCheckingClaude.call(id, "bash", buildJsonObject { put("command", command) })

    @Test fun claudeKeepsTheEditAndContinuesWithoutTheThinkingBoundToTheOldHistory() = runBlocking {
        val edit = """sed -i 's/history/short/' "${'$'}FREEHAND_DIR/transcript.json""""
        PrefixCheckingClaude(bash("1", "echo one"), bash("2", edit), bash("3", "echo three"),
            PrefixCheckingClaude.text("done"), PrefixCheckingClaude.text("again")).use { server ->
            val (chat, failure) = claudeTurn(server, messages)
            assertNull(failure)
            // Only the request right after the edit is rejected, and it goes out again by itself.
            assertEquals(listOf(200, 200, 400, 200, 200), server.statuses)
            assertTrue(server.requests.drop(2).all { it.getValue("messages").jsonArray[1].jsonObject.getValue("content").toString().contains("short") })
            assertEquals("history", chat[1].toText())
            assertEquals(4, chat.last().parts.count { it is UIMessagePart.Reasoning })
            assertTrue(runtime.store.summary(chat).let { it.active && !it.pending })
            assertNull(claudeTurn(server, chat + UIMessage.user("next")).second)
            assertEquals(200, server.statuses.last())
            assertEquals(6, server.statuses.size)
        }
    }

    @Test fun claudeHistoryIsStableWithoutAnEdit() = runBlocking {
        PrefixCheckingClaude(bash("1", "echo one"), bash("2", "echo two"),
            PrefixCheckingClaude.text("done"), PrefixCheckingClaude.text("again")).use { server ->
            val (chat, _) = claudeTurn(server, messages)
            claudeTurn(server, chat + UIMessage.user("next"))
            assertEquals(listOf(200, 200, 200, 200), server.statuses)
        }
    }

    @Test fun rejectedCandidateRollsBackOnceWithoutLosingOrReexecutingTheReceipt() = runBlocking {
        val receipt = execute("""echo mark >> calls; sed -i 's/history/short/' "${'$'}FREEHAND_DIR/transcript.json"""")
        assertTrue(runtime.finishBatch(1) is FreehandEditLoaded)
        val identity = createWorkspaceToolSnapshot(row, repo, loadWorkspace = repo::getById).tools.single().workspaceIdentity!!
        val call = intents.single().copy(
            output = listOf(UIMessagePart.Text(receipt.toString())),
            metadata = JsonObject(intents.single().metadata.orEmpty() +
                (me.rerere.rikkihub.data.ai.tools.WORKSPACE_TOOL_IDENTITY to Json.encodeToJsonElement(identity))),
        )
        val raw = messages + UIMessage(role = MessageRole.ASSISTANT, parts = listOf(call))
        val provider = ScriptedProvider(ArrayDeque(listOf(
            ScriptedAttempt(emptyList(), HttpException("invalid message structure", 400)),
            textStepScript("ok", usage = TokenUsage(promptTokens = 14, completionTokens = 1, totalTokens = 15)),
        )))
        val settings = testSettings(model)
        val slice = createWorkspaceToolSnapshot(row, repo, loadWorkspace = repo::getById)
        val saved = mutableListOf<List<UIMessage>>()
        val tavern = TavernRuntime()
        try {
            val prepared = TurnPreparation(tavern).prepare(TurnRequest(assistant, settings, model, conversation.id,
                JsonObject(emptyMap()), emptySet(), emptySet(), null, raw,
                userName = "user", charName = "assistant", freehandMode = true))
            val chunks = testGenerationLoop(provider, FakeContext(tmp.root)).generateTextObserved(
                settings, model, raw, assistant = assistant, turn = prepared, conversationId = conversation.id,
                toolSnapshotProvider = {
                    ChatToolSnapshot(slice.tools, slice.tools.associateBy { it.name }, wirePolicy = slice.wirePolicy)
                },
                persistToolCheckpoint = { saved += it },
            ).flowOn(runtime).toList()
            assertEquals(2, provider.streamMessages.size)
            assertTrue(provider.streamMessages.first().any { it.toText() == "short" })
            assertTrue(provider.streamMessages.last().any { it.toText() == "history" })
            assertEquals(call.output, provider.streamMessages.first().last().getTools().single().output)
            val retried = provider.streamMessages.last().last().getTools().single().output
            assertEquals(call.output, retried.dropLast(1))
            assertTrue((retried.last() as UIMessagePart.Text).text.startsWith("Your edit to transcript.json did not take effect " +
                "because the model API rejected the edited history (invalid message structure)."))
            assertEquals("mark\n", File(manager.filesDir(row.root), "calls").readText())
            val final = chunks.filterIsInstance<GenerationChunk.Messages>().last().messages
            assertEquals(15, final.last().usage?.totalTokens)
            assertEquals("history", final[1].toText())
            assertEquals(call.output, final[3].getTools().single().output)
            assertEquals(final[3].getTools(), saved.single().last().getTools())
            assertFalse(runtime.store.summary(raw).active)
        } finally {
            tavern.close()
        }
    }

    @Test fun scopedSubdirectoryAndReceiptsUseTheCorrectGuestPaths() = runBlocking {
        val sub = File(manager.filesDir(row.root), "任务 ' A").apply { mkdirs() }
        runtime = create(conversation.copy(workspaceCwd = "/workspace/${sub.name}", workspaceCwdScoped = true))
        runtime.preflight()
        runtime.project(messages, "bash")
        runtime.beginBatch(messages, "bash")
        val receipt = execute("""printf 'a%.0s' {1..20000}; echo note > written""")
        assertTrue(File(sub, "written").isFile)
        val request = starts.single()
        assertEquals(sub.name, request.mounts.filesScope)
        assertTrue(request.mounts.deviceMounts.isEmpty())
        val path = receipt.getValue("stdout_path").jsonPrimitive.content
        assertTrue(path.startsWith("/.freehand/outputs/"))
        assertEquals(20000L, File(runtime.store.exchange, path.removePrefix("/.freehand/")).length())
    }

    @Test fun nonStreamingReplyRespectsSingleToolAndMissingUsage() = runBlocking {
        val provider = ScriptedProvider(ArrayDeque(), ArrayDeque(listOf(
            TextGenerationResult("answer", model.modelId, UIMessage.assistant("done"), "stop"),
        )))
        val settings = testSettings(model)
        val slice = createWorkspaceToolSnapshot(row, repo, loadWorkspace = repo::getById)
        val tavern = TavernRuntime()
        try {
            val actor = assistant.copy(streamOutput = false)
            val prepared = TurnPreparation(tavern).prepare(TurnRequest(actor, settings, model, conversation.id,
                JsonObject(emptyMap()), emptySet(), emptySet(), null, messages,
                userName = "user", charName = "assistant", freehandMode = true))
            val result = testGenerationLoop(provider, FakeContext(tmp.root)).generateTextObserved(
                settings, model, messages, assistant = actor, turn = prepared, conversationId = conversation.id,
                toolSnapshotProvider = {
                    ChatToolSnapshot(slice.tools, slice.tools.associateBy { it.name }, wirePolicy = slice.wirePolicy)
                },
                persistToolCheckpoint = { error("unexpected execution") },
            ).flowOn(runtime).toList()
            assertNull(result.filterIsInstance<GenerationChunk.StepFinished>().single().usage)
            assertEquals(1, provider.generateCalls)
            assertTrue(provider.generateParams.single().model.tools.isEmpty())
            assertEquals(listOf("bash"), provider.generateParams.single().tools.map { it.name })
            assertTrue(starts.isEmpty())
        } finally {
            tavern.close()
        }
    }

    @Test fun directReplyDoesNotExecuteMarkdownOrAttachSearch() = runBlocking {
        val provider = ScriptedProvider(ArrayDeque(listOf(textStepScript("bash: touch ran"))))
        val settings = testSettings(model)
        val slice = createWorkspaceToolSnapshot(row, repo, loadWorkspace = repo::getById)
        val tavern = TavernRuntime()
        try {
            val prepared = TurnPreparation(tavern).prepare(TurnRequest(assistant, settings, model, conversation.id,
                JsonObject(emptyMap()), emptySet(), emptySet(), null, messages,
                userName = "user", charName = "assistant", freehandMode = true))
            testGenerationLoop(provider, FakeContext(tmp.root)).generateTextObserved(
                settings, model, messages, assistant = assistant, turn = prepared, conversationId = conversation.id,
                toolSnapshotProvider = {
                    ChatToolSnapshot(slice.tools, slice.tools.associateBy { it.name }, wirePolicy = slice.wirePolicy)
                },
                persistToolCheckpoint = { error("unexpected execution") },
            ).flowOn(runtime).toList()
            val request = provider.streamParams.single()
            assertTrue(request.model.tools.isEmpty())
            assertEquals(listOf("bash"), request.tools.map { it.name })
            assertEquals("my assistant\n" + runtime.prompt("bash", emptyList(), PromptTexts.ORIGINAL_EN), provider.streamMessages.single().first().toText())
            assertTrue(starts.isEmpty())
        } finally {
            tavern.close()
        }
    }

    @Test fun crossTurnReadbackSurvivesCloseAndReMaterializesUntilPolicyChanges() = runBlocking {
        val identity = createWorkspaceToolSnapshot(row, repo, loadWorkspace = repo::getById).tools.single().workspaceIdentity!!
        val receipt = execute("""printf 'HEAD-'; printf 'x%.0s' {1..18000}; printf 'MIDDLE_SECRET'; printf 'y%.0s' {1..4000}""")
        val guestPath = receipt.getValue("stdout_path").jsonPrimitive.content
        val localCopy = File(runtime.store.exchange, guestPath.removePrefix("/.freehand/"))
        assertTrue(localCopy.isFile)
        assertTrue(runtime.close())
        assertFalse(File(runtime.store.exchange, "transcript.json").exists())
        assertTrue(localCopy.isFile)

        // Delete the guest copy to simulate model cleanup; next turn re-materializes from FreehandOutputStore.
        assertTrue(localCopy.delete())
        val recordedCall = intents.last().copy(
            output = listOf(UIMessagePart.Text(receipt.toString())),
            metadata = JsonObject(intents.last().metadata.orEmpty() + mapOf(
                me.rerere.rikkihub.data.ai.tools.WORKSPACE_TOOL_IDENTITY to Json.encodeToJsonElement(identity),
            )),
        )
        val turn2History = messages + UIMessage(role = MessageRole.ASSISTANT, parts = listOf(recordedCall)) + UIMessage.user("read middle")
        val nextTurn = create()
        try {
            val projected = nextTurn.project(turn2History, "bash")
            val replayedJson = Json.parseToJsonElement(projected[3].getTools().single().output.single().let { (it as UIMessagePart.Text).text }).jsonObject
            assertEquals(guestPath, replayedJson["stdout_path"]?.jsonPrimitive?.content)
            assertTrue(localCopy.isFile && localCopy.readText().contains("MIDDLE_SECRET"))

            // Narrowing scope changes stamp -> old readback path is revoked immediately.
            val sub = File(manager.filesDir(row.root), "sub").apply { mkdirs() }
            val narrowed = create(conversation.copy(workspaceCwd = "/workspace/sub", workspaceCwdScoped = true))
            val narrowedProjected = narrowed.project(turn2History, "bash")
            val narrowedJson = Json.parseToJsonElement(narrowedProjected[3].getTools().single().output.single().let { (it as UIMessagePart.Text).text }).jsonObject
            assertNull(narrowedJson["stdout_path"])
            assertTrue(narrowedJson["stdout_notice"]!!.jsonPrimitive.content.contains("失效"))
        } finally {
            nextTurn.close()
        }
    }

    @Test fun promptStatesWhereCommandsRunInTheSelectedTemplate() = runBlocking {
        val data = PromptRegistry.data
        fun texts(id: String) = PromptTexts.of(data.builtins.getValue(id), data, "Mika")
        val scoped = create(conversation.copy(workspaceCwd = "novel"))
        val zh = scoped.prompt("bash", emptyList(), texts(PromptRegistry.ORIGINAL_ZH))
        assertTrue(zh, zh.startsWith("你运行在一个极简框架中。"))
        assertTrue(zh, "/.freehand/transcript.json" in zh && "你可以使用的工具是 bash。" in zh)
        assertTrue(zh, zh.lines().last().startsWith("命令在 Android 设备上的 Linux 环境（"))
        assertTrue(zh, zh.endsWith("起始目录是 /workspace/novel。"))
        val en = scoped.prompt("bash", emptyList(), PromptTexts.ORIGINAL_EN)
        assertTrue(en, en.endsWith("on an Android device, starting in /workspace/novel."))
        val off = create(ws = row.copy(toolEnablement = """{"workspace_shell":false}"""))
        assertEquals("工作区已关闭命令执行。可以直接处理收到的资料。", off.prompt(null, emptyList(), texts(PromptRegistry.ORIGINAL_ZH)))
        assertEquals("工作区已关闭命令执行。我可以直接处理收到的资料。", off.prompt(null, emptyList(), texts(PromptRegistry.ROLEPLAY_ZH)))
    }

    @Test fun parentSymlinkAppFilesRootPassesProotRequiredBindCheck() = runBlocking {
        // Android's Context.filesDir uses /data/user/0 -> /data/data; ProotLauncher requires canonical bind sources.
        val realDataDir = tmp.newFolder("data-data-pkg-files")
        val userZeroLink = File(tmp.root, "data-user-0-pkg-files").toPath()
        java.nio.file.Files.createSymbolicLink(userZeroLink, realDataDir.toPath())
        val viaSymlink = FreehandBashExecutor.create(userZeroLink.toFile(), tmp.newFolder("uploads-via-link"), repo, row, conversation, model, assistant)
        try {
            assertEquals(viaSymlink.store.exchange.canonicalFile, viaSymlink.store.exchange.absoluteFile.normalize())
            val prootArgs = me.rerere.workspace.ProotLauncher.buildCommand(
                proot = File("/bin/true"),
                filesDir = manager.filesDir(row.root),
                linuxDir = manager.linuxDir(row.root),
                bindMounts = listOf(me.rerere.workspace.WorkspaceBindMount(viaSymlink.store.exchange.apply { mkdirs() }, "/.freehand", required = true)),
            )
            assertTrue(prootArgs.any { it.endsWith(":/.freehand") })
        } finally {
            viaSymlink.close()
        }
    }
}

private object KeyStoreProvider : Provider("AndroidKeyStore", 1.0, "test keys") {
    private fun readResolve(): Any = KeyStoreProvider

    init {
        put("KeyStore.AndroidKeyStore", OneKeyStore::class.java.name)
    }
}

/** Answers every alias with the same test key. */
class OneKeyStore : KeyStoreSpi() {
    override fun engineGetKey(alias: String, password: CharArray?): Key = SecretKeySpec(ByteArray(32) { 1 }, "HmacSHA256")
    override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
    override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
    override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null
    override fun engineGetCertificate(alias: String): Certificate? = null
    override fun engineGetCreationDate(alias: String): Date? = null
    override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<out Certificate>?) = error("unused")
    override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<out Certificate>?) = error("unused")
    override fun engineSetCertificateEntry(alias: String, cert: Certificate) = error("unused")
    override fun engineDeleteEntry(alias: String) = error("unused")
    override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()
    override fun engineContainsAlias(alias: String) = true
    override fun engineSize() = 1
    override fun engineIsKeyEntry(alias: String) = true
    override fun engineIsCertificateEntry(alias: String) = false
    override fun engineGetCertificateAlias(cert: Certificate): String? = null
}

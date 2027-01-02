package me.rerere.rikkihub.data.board

import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.FakeContext
import me.rerere.rikkihub.data.ai.ScriptedProvider
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.UsageTestDAO
import me.rerere.rikkihub.data.ai.testChatModel
import me.rerere.rikkihub.data.ai.testGenerationLoop
import me.rerere.rikkihub.data.ai.testSettings
import me.rerere.rikkihub.data.cli.AGY_CONTENT_SAFETY_ERROR
import me.rerere.rikkihub.data.cli.AGY_EXECUTOR_ERROR
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AcpPromptResult
import me.rerere.rikkihub.data.cli.AcpSession
import me.rerere.rikkihub.data.cli.AcpSessionChannelTest.FakeAgent
import me.rerere.rikkihub.data.cli.AcpSessionManager
import me.rerere.rikkihub.data.cli.AgyGuardEvalContext
import me.rerere.rikkihub.data.cli.AgyGuardEvaluator
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.BridgeTool
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.dao.WorkDAO
import me.rerere.rikkihub.data.db.entity.BoardStewardMessageEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.toSnapshot
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.service.WorkTarget
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.service.CompressRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.uuid.Uuid

class BoardAgyHostTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before fun setUp() {
        Dispatchers.setMain(Dispatchers.Default)
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test fun sweepRemovesSessionsNoStewardRefersTo() {
        val profile = tempFolder.newFolder("profile")
        val kept = Uuid.random().toString()
        val orphan = Uuid.random().toString()
        fun make(path: String, dir: Boolean = false) = File(profile, path).apply {
            parentFile?.mkdirs()
            if (dir) mkdirs() else writeText("x")
        }
        val keptFiles = listOf(make("antigravity-cli/conversations/$kept.pb"), make("antigravity-cli/brain/$kept", dir = true))
        val orphanFiles = listOf(
            make("antigravity-cli/conversations/$orphan.pb"),
            make("antigravity-cli/brain/$orphan", dir = true),
            make("antigravity-cli/annotations/$orphan.json"),
        )
        val notASession = make("antigravity-cli/conversations/index.json")
        // A link in brain/ must go as a link, never by following it.
        val outside = tempFolder.newFolder("outside").also { File(it, "keep.txt").writeText("x") }
        val link = File(profile, "antigravity-cli/brain/${Uuid.random()}").toPath()
        java.nio.file.Files.createSymbolicLink(link, outside.toPath())
        val history = make("rkboard/history/conv-a.md")
        val oldHistory = make("rkboard/history/conv-gone.md")

        BoardAgyHost.sweep(profile, referencedSessions = setOf(kept), conversations = setOf("conv-a"))

        keptFiles.forEach { assertTrue("$it kept", it.exists()) }
        orphanFiles.forEach { assertFalse("$it removed", it.exists()) }
        assertTrue("files not named like a session stay", notASession.exists())
        assertFalse(java.nio.file.Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue("the link's target is untouched", File(outside, "keep.txt").exists())
        assertTrue(history.exists())
        assertFalse(oldHistory.exists())
    }

    @Test fun thePromptHashFollowsWhatIsSent() {
        fun tool(description: String) = BridgeTool.Native(
            rawName = "board_dispatch",
            description = description,
            inputSchema = InputSchema.Obj(properties = buildJsonObject { putJsonObject("task") { put("type", "string") } }),
            needsApproval = false,
            execute = { emptyList() },
        )
        fun tools(description: String = "派活") = AcpLocalBridge.buildExposedTools(nativeTools = listOf(tool(description)))
        val base = BoardAgyHost.promptHash("总管", "rikkihub-steward-aaaaaaaa", tools())
        assertEquals(base, BoardAgyHost.promptHash("总管", "rikkihub-steward-aaaaaaaa", tools()))
        assertNotEquals(base, BoardAgyHost.promptHash("总管。", "rikkihub-steward-aaaaaaaa", tools()))
        assertNotEquals("the tool sheet names the server", base, BoardAgyHost.promptHash("总管", "rikkihub-steward-bbbbbbbb", tools()))
        assertNotEquals(base, BoardAgyHost.promptHash("总管", "rikkihub-steward-aaaaaaaa", tools("派维护会话")))
    }

    @Test fun anIsolatedSessionReadsOnlyItsOwnPaths() {
        val ctx = AgyGuardEvalContext(
            workspaceId = "w",
            hostFilesDir = null,
            usesSharedWorkspace = true,
            mcpServerName = "rikkihub-steward-aaaaaaaa",
            allowedMcpToolNames = setOf("rk__board_dispatch"),
            readablePaths = listOf(BoardAgyHost.brainGuestPath("s1"), BoardAgyHost.historyGuestPath("c1")),
        )
        fun decide(tool: String, args: JsonObject) = (AgyGuardEvaluator.evaluate(
            buildJsonObject {
                put("hookEventName", "PreToolUse")
                putJsonObject("toolCall") {
                    put("name", tool)
                    put("args", args)
                }
            },
            ctx,
        )["decision"] as JsonPrimitive).content
        fun read(path: String) = decide("read_file", buildJsonObject { put("AbsolutePath", path) })

        assertEquals("allow", read("/.rikkihub-agy/rkboard/history/c1.md"))
        assertEquals("allow", read("/.rikkihub-agy/antigravity-cli/brain/s1/.system_generated/logs/transcript.jsonl"))
        assertEquals("deny", read("/.rikkihub-agy/rkboard/history/c2.md"))
        assertEquals("deny", read("/.rikkihub-agy/antigravity-cli/brain/s2/notes.md"))
        assertEquals("deny", read("/.rikkihub-agy/antigravity-cli/brain/s1/../s2/notes.md"))
        assertEquals("deny", read("brain/s1/x"))
        assertEquals("deny", decide("list_dir", buildJsonObject { put("DirectoryPath", "/.rikkihub-agy/antigravity-cli/brain/s1") }))
        assertEquals("deny", decide("write_file", buildJsonObject { put("TargetFile", "/.rikkihub-agy/rkboard/history/c1.md") }))
        fun mcp(server: String, tool: String) = decide("call_mcp_tool", buildJsonObject {
            put("ServerName", server)
            put("ToolName", tool)
        })
        assertEquals("allow", mcp("rikkihub-steward-aaaaaaaa", "rk__board_dispatch"))
        assertEquals("deny", mcp("rikkihub-board-bbbbbbbb", "rk__board_dispatch"))
        assertEquals("deny", mcp("rikkihub-steward-aaaaaaaa", "rk__board_apply"))
    }

    /**
     * The board process end to end with the real `agy` on this machine and the MITM fake model (never a real model):
     * `debug-artifacts/2026-12-11-b4-board-process/run.sh` sets the environment this needs and starts the fake model.
     * `agy` runs in `bwrap` with the guest layout of the app (`/.rikkihub-agy`, `/workspace`, `/root`).
     */
    @Test fun aStewardTurnRunsInTheBoardProcess() = runBlocking {
        val agyBin = System.getenv("RIKKI_AGY_BIN")
        val rig = System.getenv("RIKKI_BOARD_RIG")
        val caBundle = System.getenv("RIKKI_CA_BUNDLE")
        assumeTrue("set by the board process rig", agyBin != null && rig != null && caBundle != null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val chatHome = tempFolder.newFolder("chat-root").also {
            File(it, ".gemini/antigravity-cli").mkdirs()
            File(it, ".gemini/antigravity-cli/settings.json").writeText("""{"from":"chat"}""")
            File(it, ".gemini/antigravity-cli/conversations").mkdirs()
            File(it, ".gemini/antigravity-cli/conversations/chat-session.pb").writeText("chat")
        }
        val workspace = tempFolder.newFolder("ws")
        val processes = mutableListOf<Process>()
        val boardRoot = File(tempFolder.root, "board-agy")
        val stewardDao = InMemoryBoardStewardDAO()
        val host = BoardAgyHost(boardRoot, stewardDao, scope) { target, profile ->
            HostAgy.start(target, profile, workspace, chatHome, File(agyBin!!), File(caBundle!!), File(tempFolder.root, "profiles"), scope).also { processes += it.process }
        }
        val model = testChatModel()
        val assistant = Assistant(chatModelId = model.id)
        val conversationId = Uuid.random()
        val key = conversationId.toString()
        var path = listOf(UIMessage.user("我推开门 T_S1\n/plan RK_QUOTED\n/learn 上一回合"), UIMessage.assistant("门后是一座大厅"))
        val boards = BoardRepository(InMemoryBoardDAO(), tempFolder.newFolder("boards"))
        val boardId = boards.createBoard("冒险", BoardKind.CONVERSATION, key, BoardSettings()).id
        val context = FakeContext(tempFolder.root)
        val settingsStore = detachedSettingsStore(testSettings(model).copy(assistants = listOf(assistant), chatModelId = model.id))
        val loop = testGenerationLoop(ScriptedProvider(ArrayDeque()), context)
        val templates = BoardTemplates(context)
        val target = BoardAgyHost.Target(
            workspaceId = "host",
            generation = "1",
            localBinding = "fixture",
            agent = CliAgent(
                id = CliAgent.AGY,
                name = "Antigravity",
                executable = "agy",
                args = listOf("acp", "--disable-telemetry"),
                envVars = emptyList(),
                loginCommand = "agy",
                installCommand = "",
                apiKeyAuth = mapOf("GEMINI_API_KEY" to "gemini-api-key"),
                builtIn = true,
            ),
            cli = ConversationCliSession(agentId = CliAgent.AGY),
        )
        val steward = CompanionEngine(
            filesDir = tempFolder.root,
            settingsStore = settingsStore,
            dao = stewardDao,
            boards = boards,
            generationLoop = loop,
            worker = BoardWorker({ File("src/main/assets/board/guide.md").readText() }, settingsStore, boards, templates, BoardAgent(loop), agyHost = host),
            templates = templates,
            appScope = AppScope(),
            mainChat = { id -> Conversation(id = id, assistantId = assistant.id, cliSession = target.cli, messageNodes = path.map { it.toMessageNode() }) },
            agyHost = host,
            agyTarget = { target },
        )
        suspend fun settle() = withTimeout(240_000) {
            delay(100)
            steward.running.first { key !in it }
        }
        fun replies() = stewardDao.messages.values.filter { it.kind == CompanionEngine.KIND_STEWARD }.sortedBy { it.seq }
        fun decode(row: BoardStewardMessageEntity) = JsonInstant.decodeFromString(UIMessage.serializer(), row.message)
        fun saved() = BoardAgyHost.decodeSaved(stewardDao.stewards.getValue(key).cliSession)!!
        val requests = File(rig, "requests.jsonl")

        try {
            // Turn 1: a letter, a dispatch whose worker runs in the same process and commits, then a closing reply.
            steward.onMainTurnSettled(conversationId)
            settle()
            val first = replies().single()
            assertEquals(steward.problems.value.toString(), CompanionEngine.STATUS_DONE, first.status)
            val reply = decode(first)
            assertTrue(reply.toText(), reply.toText().contains("STEWARD_DONE_1"))
            val feed = requests.readLines().first { "RK_QUOTED" in it && "flash-lite" !in it }
            assertTrue("feed still contains original text", "/plan RK_QUOTED" in feed)
            assertFalse("feed is data", "is a [Slash Command]" in feed)
            assertEquals(listOf("LETTER_1"), stewardDao.mail.values.map { it.text })
            assertEquals(
                kotlinx.serialization.json.JsonPrimitive(80),
                boards.resolve(boardId, key, path.map { it.id.toString() })?.toSnapshot()?.state?.get("hp"),
            )
            val card = reply.parts.filterIsInstance<UIMessagePart.Tool>().single { it.metadata?.containsKey(CompanionEngine.RUN_ID_KEY) == true }
            val runId = (card.metadata!![CompanionEngine.RUN_ID_KEY] as JsonPrimitive).content
            assertTrue("the run log is written", File(tempFolder.root, "subagent_runs/$runId.json").exists())
            val firstSession = saved()
            assertTrue(firstSession.serverName, firstSession.serverName.matches(Regex("rikkihub-steward-[0-9a-f]{8}")))
            val data = File(boardRoot, "profile/antigravity-cli")
            assertEquals("""{"from":"chat"}""", File(data, "settings.json").readText())
            assertFalse("the chat's sessions are not copied", File(data, "conversations/chat-session.pb").exists())

            // Turn 2: the same session, kept open in the process.
            path = path + UIMessage.assistant("守卫拔出了剑") + UIMessage.user("我举起盾 T_S2")
            steward.onMainTurnSettled(conversationId)
            settle()
            assertTrue(decode(replies().last()).toText().contains("STEWARD_DONE_2"))
            assertEquals(firstSession.acpSessionId, saved().acpSessionId)
            assertEquals(1, processes.size)

            // Turn 3: the process is gone; the next turn starts it and resumes the saved session with its appended prompt.
            kill(processes.last())
            processes.last().waitFor()
            path = path + UIMessage.assistant("守卫后退") + UIMessage.user("我冲过去 T_S3")
            steward.onMainTurnSettled(conversationId)
            settle()
            assertEquals(2, processes.size)
            assertTrue(decode(replies().last()).toText().contains("STEWARD_DONE_3"))
            assertEquals(firstSession.acpSessionId, saved().acpSessionId)
            val resumedRequest = requests.readLines().last { "T_S3" in it }
            assertTrue(
                "the resumed session keeps the steward prompt",
                ("You are the steward of a board" in resumedRequest || "你是一块看板的总管" in resumedRequest) &&
                    "本看板：「冒险」" in resumedRequest,
            )
            assertTrue("and its history", "T_S1" in resumedRequest)

            // Turn 4: a read outside its own paths is refused by the guard.
            steward.request(conversationId, CompanionEngine.Source.STEWARD_VIEW, "看看 /etc/hostname T_S4")
            settle()
            assertTrue(decode(replies().last()).toText().contains("DENIED_SEEN"))
            assertTrue(requests.readLines().any { "当前后台会话无法调用工具" in it })

            // Turn 5: stopping during a dispatch cancels the worker; nothing is committed.
            steward.request(conversationId, CompanionEngine.Source.STEWARD_VIEW, "再派一次 T_S5")
            withTimeout(120_000) { while (requests.readLines().none { "\"pending\": \"board:T_SLOW\"" in it }) delay(200) }
            val revisions = boards.resolve(boardId, key, path.map { it.id.toString() })?.id
            steward.stop(conversationId)
            assertEquals(CompanionEngine.STATUS_STOPPED, replies().last().status)
            delay(1_000)
            assertEquals(revisions, boards.resolve(boardId, key, path.map { it.id.toString() })?.id)

            // A new session must receive the earlier exchange before it chooses whether to read a file.
            boards.updateSettings(boardId) { it.copy(instructions = "多用表格") }
            steward.request(conversationId, CompanionEngine.Source.STEWARD_VIEW, "读一下以前的记录 T_S6")
            settle()
            assertTrue(decode(replies().last()).toText().contains("HISTORY_READ"))
            assertNotEquals(firstSession.acpSessionId, saved().acpSessionId)
            assertNotEquals(firstSession.serverName, saved().serverName)
            val rebuilt = requests.readLines().first { "T_S6" in it && "flash-lite" !in it }
            assertTrue("the first model input includes the earlier assignment", "我推开门 T_S1" in rebuilt)
            assertTrue("the first model input includes the prior reply", "STEWARD_DONE_1" in rebuilt)
            assertFalse("historical commands stay inert", "is a [Slash Command]" in rebuilt)
            val history = File(boardRoot, "profile/rkboard/history/$key.md").readText()
            assertTrue(history, "我推开门 T_S1" in history && "STEWARD_DONE_1" in history)

            val before = stewardDao.getMessages(key)
            steward.compress(conversationId, CompressRequest(keepRecent = 2), operationId = "steward-probe").getOrThrow()
            val checkpoint = stewardDao.getMessages(key).single { it.kind == CompanionEngine.KIND_CHECKPOINT }
            assertEquals("", stewardDao.getSteward(key)?.cliSession)
            val summary = decode(checkpoint)
            assertTrue(summary.isContextCheckpoint)
            assertTrue(summary.toText().isNotBlank())
            assertTrue(summary.checkpointMeta?.usage != null)
            val material = requests.readLines().last { "Write the final structured summary" in it && "flash-lite" !in it }
            assertTrue("summary material keeps original command", "/plan RK_QUOTED" in material)
            assertFalse("summary never executes commands", "is a [Slash Command]" in material)
            steward.request(conversationId, CompanionEngine.Source.STEWARD_VIEW, "/plan RK_PLAN_AGAIN\n/learn 仅供引用")
            settle()
            val sent = requests.readLines().last { "RK_PLAN_AGAIN" in it && "flash-lite" !in it }
            assertTrue("command preserved across rebuild", "/plan is a [Slash Command]" in sent)
            assertFalse("only the direct command can expand", "/learn is a [Slash Command]" in sent)
            val resumedHistory = File(boardRoot, "profile/rkboard/history/$key.md").readText()
            assertTrue(summary.toText() in resumedHistory)
            assertFalse("我推开门 T_S1" in resumedHistory)
            steward.revokeCheckpoints(conversationId, summary.id, cascadeLater = true).getOrThrow()
            assertEquals(before, stewardDao.getMessages(key).take(before.size))
        } finally {
            processes.forEach(::kill)
            scope.cancel()
        }
    }

    /** `agy` on this machine, started the way the app starts the board process, inside `bwrap` with the app's guest layout. */
    private class HostAgy(
        val process: Process,
        override val session: AcpSession,
        override val bridge: AcpLocalBridge,
    ) : BoardAgyHost.Process {
        override val isAlive get() = process.isAlive && !session.isClosed
        override suspend fun <T> operation(block: suspend () -> T): T = block()
        override suspend fun close() {
            session.close()
            bridge.close()
            kill(process)
        }

        companion object {
            suspend fun start(
                target: BoardAgyHost.Target,
                profile: File,
                workspace: File,
                chatHome: File,
                agyBin: File,
                bundle: File,
                profiles: File,
                scope: CoroutineScope,
            ): HostAgy {
                val launch = target.launch(profile, workspace)
                val bridge = AcpLocalBridge().start()
                AgyProfileStore(profiles).writeRuntimeEnv(profile, bridge.hookEndpointUrl, bridge.hookToken)
                val command = AcpSessionManager.buildLaunchCommand(
                    launch.agent.executable,
                    launch.agent.args + listOf("--gemini-dir", AgyProfileStore.GUEST_DIR, "--agent", launch.agyAgentName!!),
                    hasAgyProfile = true,
                    setupScript = launch.setupScript,
                )
                val sandbox = listOf(
                    "bwrap", "--die-with-parent", "--tmpfs", "/",
                    "--ro-bind", "/usr", "/usr", "--symlink", "usr/bin", "/bin", "--symlink", "usr/lib", "/lib", "--symlink", "usr/lib64", "/lib64",
                    "--ro-bind", "/etc", "/etc", "--proc", "/proc", "--dev", "/dev", "--tmpfs", "/tmp",
                    "--ro-bind", agyBin.canonicalPath, "/opt/agy/agy", "--ro-bind", bundle.canonicalPath, "/opt/ca/bundle.pem",
                    "--bind", profile.canonicalPath, AgyProfileStore.GUEST_DIR, "--bind", workspace.canonicalPath, launch.cwd,
                    "--bind", chatHome.canonicalPath, "/root", "--chdir", launch.cwd, "--clearenv",
                    "--setenv", "PATH", "/opt/agy:/usr/bin:/bin", "--setenv", "HOME", "/root", "--setenv", "TERM", "dumb",
                    "--setenv", "GEMINI_API_KEY", "mock-key", "--setenv", "SSL_CERT_FILE", "/opt/ca/bundle.pem",
                    "--setenv", "HTTPS_PROXY", "http://127.0.0.1:18443", "--setenv", "https_proxy", "http://127.0.0.1:18443",
                    "--setenv", "NO_PROXY", "127.0.0.1,localhost", "--setenv", "no_proxy", "127.0.0.1,localhost",
                    "--",
                )
                val process = ProcessBuilder(sandbox + command).start()
                val session = AcpSession(process.inputStream, process.outputStream, process.errorStream, scope) { kill(process) }
                val agent = session.initialize()
                if (agent.authMethods.any { it.id == "gemini-api-key" }) session.authenticate("gemini-api-key")
                return HostAgy(process, session, bridge)
            }
        }
    }

    @Test fun completedAgyTurnAndTerminalReplyEnforceOnlineAgyEndAndOfflineSafetyChecks() {
        val okTool = UIMessagePart.Tool(
            toolCallId = "t1",
            toolName = AcpParts.TOOL_PREFIX + "read_file",
            input = "{}",
            output = listOf(UIMessagePart.Text("ok")),
            metadata = buildJsonObject { putJsonObject(AcpParts.META_KEY) { put("status", "completed") } },
        )
        val failedReadTool = UIMessagePart.Tool(
            toolCallId = "t2",
            toolName = AcpParts.TOOL_PREFIX + "read_file",
            input = "{}",
            output = listOf(UIMessagePart.Text("not found")),
            metadata = buildJsonObject { putJsonObject(AcpParts.META_KEY) { put("status", "failed") } },
        )
        val normalReply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(okTool, UIMessagePart.Text("总结完成")))
        val completeEnd = AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.COMPLETE)

        assertTrue(completedAgyTurn(AcpPromptResult("end_turn", null, agyEnd = completeEnd), normalReply))

        // Online verified quote containing an error marker is allowed when AgyEnd.kind == COMPLETE (no full-history re-scan).
        val verifiedQuoteReply = UIMessage.assistant("$AGY_EXECUTOR_ERROR demo")
        val verifiedEnd = AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.COMPLETE, verifiedQuote = true)
        assertTrue(completedAgyTurn(AcpPromptResult("end_turn", null, agyEnd = verifiedEnd), verifiedQuoteReply))

        // Online unverified COMPLETE with error candidate in tail MUST still be rejected (P0-4 double guard).
        assertFalse(completedAgyTurn(AcpPromptResult("end_turn", null, agyEnd = completeEnd), verifiedQuoteReply))
        assertFalse(completedAgyTurn(AcpPromptResult("end_turn", null, agyEnd = completeEnd), UIMessage.assistant("$AGY_CONTENT_SAFETY_ERROR.")))

        // Every non-COMPLETE AgyEnd must be rejected even if stopReason == "end_turn" and text looks normal.
        for (kind in AcpPromptResult.AgyEnd.Kind.entries.filter { it != AcpPromptResult.AgyEnd.Kind.COMPLETE }) {
            val end = AcpPromptResult.AgyEnd(kind)
            assertFalse(
                "kind=$kind must fail completedAgyTurn",
                completedAgyTurn(AcpPromptResult("end_turn", null, agyEnd = end), normalReply),
            )
            val readFailReply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(failedReadTool, UIMessagePart.Text("可读部分")))
            assertFalse(
                "kind=$kind must block read-only failure downgrade",
                readFailReply.hasTerminalAgyReply(end) { AcpParts.status(it) in setOf("completed", "failed") },
            )
        }

        // handoffUncertain and non-explicit stopReason always fail even with COMPLETE AgyEnd.
        assertFalse(completedAgyTurn(AcpPromptResult("end_turn", null, handoffUncertain = true, agyEnd = completeEnd), normalReply))
        assertFalse(completedAgyTurn(AcpPromptResult("end_turn", null, hasExplicitStopReason = false, agyEnd = completeEnd), normalReply))

        // Read-only failure downgrade is allowed ONLY when AgyEnd.kind == COMPLETE (or offline null).
        val readFailReply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(failedReadTool, UIMessagePart.Text("可读部分")))
        assertTrue(readFailReply.hasTerminalAgyReply(completeEnd) { AcpParts.status(it) in setOf("completed", "failed") })

        // Offline (end == null) rejects bare content safety error and executor error via isAgyErrorCandidate().
        val safetyReply = UIMessage.assistant("$AGY_CONTENT_SAFETY_ERROR.")
        assertFalse(completedAgyTurn(AcpPromptResult("end_turn", null, agyEnd = null), safetyReply))
        assertFalse(safetyReply.hasCompleteAgyReply())
        assertFalse(UIMessage.assistant("$AGY_EXECUTOR_ERROR boom").hasCompleteAgyReply())
    }

    @Test fun companionAgyTurnBlocksLegacyBoardAndReadFailuresOnSafetyAndResetsOnlyFinalTextOnMessageIdSwitch() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val model = testChatModel()
            val assistant = Assistant(chatModelId = model.id)
            val cli = ConversationCliSession(agentId = CliAgent.AGY)
            val target = BoardAgyHost.Target(
                workspaceId = "host",
                generation = "1",
                localBinding = "fixture",
                agent = CliAgent.BUILT_IN.first { it.id == CliAgent.AGY },
                cli = cli,
            )

            suspend fun runStewardScenario(
                legacyBoard: Boolean,
                onPrompt: (FakeAgent, String) -> JsonObject,
            ): Pair<List<BoardStewardMessageEntity>, String?> = withTimeout(30_000L) {
                val agent = FakeAgent()
                val acp = agent.session(scope)
                val local = AcpLocalBridge().start()
                val stewardDao = InMemoryBoardStewardDAO()
                val boardRoot = tempFolder.newFolder()
                val host = BoardAgyHost(boardRoot, stewardDao, scope) { _, _ ->
                    object : BoardAgyHost.Process {
                        override val session = acp
                        override val bridge = local
                        override val isAlive = true
                        override suspend fun <T> operation(block: suspend () -> T): T = block()
                        override suspend fun close() { session.close() }
                    }
                }
                val conversationId = Uuid.random()
                val key = conversationId.toString()
                val path = listOf(UIMessage.user("记录当前状态"), UIMessage.assistant("好的"))
                val boards = BoardRepository(InMemoryBoardDAO(), tempFolder.newFolder())
                val activeAssistant = if (legacyBoard) {
                    boards.createBoard("旧看板", BoardKind.CONVERSATION, key, BoardSettings(mainAware = true))
                    assistant
                } else {
                    assistant.copy(collaboration = CollaborationConfig(mode = CollaborationMode.TRINE))
                }
                val context = FakeContext(tempFolder.newFolder())
                val settingsStore = detachedSettingsStore(
                    testSettings(model).copy(assistants = listOf(activeAssistant), chatModelId = model.id),
                )
                val loop = testGenerationLoop(ScriptedProvider(ArrayDeque()), context)
                val templates = BoardTemplates(context)
                val steward = CompanionEngine(
                    filesDir = tempFolder.newFolder(),
                    settingsStore = settingsStore,
                    dao = stewardDao,
                    boards = boards,
                    generationLoop = loop,
                    worker = BoardWorker({ "" }, settingsStore, boards, templates, BoardAgent(loop), agyHost = host),
                    templates = templates,
                    appScope = AppScope(),
                    mainChat = { id ->
                        Conversation(
                            id = id,
                            assistantId = activeAssistant.id,
                            cliSession = cli,
                            messageNodes = path.map { it.toMessageNode() },
                        )
                    },
                    agyHost = host,
                    agyTarget = { target },
                )
                try {
                    acp.initialize(isBuiltInAgy = true)
                    steward.request(conversationId, CompanionEngine.Source.STEWARD_VIEW, "检查一下")
                    val call = agent.next { it["method"] == JsonPrimitive("session/prompt") }
                    val sid = call.getValue("params").jsonObject.getValue("sessionId").jsonPrimitive.content
                    val result = onPrompt(agent, sid)
                    agent.reply(call.getValue("id"), result)
                    steward.running.first { key !in it }
                    val rows = stewardDao.messages.values.filter { it.kind == CompanionEngine.KIND_STEWARD }.sortedBy { it.seq }
                    rows to steward.problems.value[key]
                } finally {
                    acp.close()
                    local.close()
                }
            }

            try {
                // 1. Legacy board + read_file failure + bare safety error -> MUST be STATUS_FAILED (not STATUS_DONE or STATUS_PARTIAL).
                val (failedRows, _) = runStewardScenario(legacyBoard = true) { agent, sid ->
                    agent.send(buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("method", "session/update")
                        putJsonObject("params") {
                            put("sessionId", sid)
                            putJsonObject("update") {
                                put("sessionUpdate", "tool_call")
                                put("toolCallId", "read-1")
                                put("title", "read_file")
                                put("kind", "read")
                                put("status", "in_progress")
                                putJsonObject("rawInput") { put("AbsolutePath", "/tmp/a.txt") }
                            }
                        }
                    })
                    agent.send(buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("method", "session/update")
                        putJsonObject("params") {
                            put("sessionId", sid)
                            putJsonObject("update") {
                                put("sessionUpdate", "tool_call_update")
                                put("toolCallId", "read-1")
                                put("status", "failed")
                            }
                        }
                    })
                    agent.update(sid, "先读到了部分文字", messageId = "step-1")
                    agent.update(sid, "$AGY_CONTENT_SAFETY_ERROR.", messageId = "step-2")
                    buildJsonObject { put("stopReason", "end_turn") }
                }
                assertEquals(CompanionEngine.STATUS_FAILED, failedRows.single().status)
                val failedMessage = JsonInstant.decodeFromString(UIMessage.serializer(), failedRows.single().message)
                assertTrue("AcpParts timeline must keep tool cards intact", failedMessage.getTools().any { it.toolCallId == "read-1" })

                // 2. Non-legacy board + read_file failure + bare safety error -> MUST be STATUS_FAILED (not STATUS_PARTIAL).
                val (nonLegacyFailedRows, _) = runStewardScenario(legacyBoard = false) { agent, sid ->
                    agent.send(buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("method", "session/update")
                        putJsonObject("params") {
                            put("sessionId", sid)
                            putJsonObject("update") {
                                put("sessionUpdate", "tool_call")
                                put("toolCallId", "read-2")
                                put("title", "read_file")
                                put("kind", "read")
                                put("status", "in_progress")
                                putJsonObject("rawInput") { put("AbsolutePath", "/tmp/a.txt") }
                            }
                        }
                    })
                    agent.send(buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("method", "session/update")
                        putJsonObject("params") {
                            put("sessionId", sid)
                            putJsonObject("update") {
                                put("sessionUpdate", "tool_call_update")
                                put("toolCallId", "read-2")
                                put("status", "failed")
                            }
                        }
                    })
                    agent.update(sid, "读失败后的可见说明", messageId = "step-1")
                    agent.update(sid, "$AGY_CONTENT_SAFETY_ERROR.", messageId = "step-2")
                    buildJsonObject { put("stopReason", "end_turn") }
                }
                assertEquals(CompanionEngine.STATUS_FAILED, nonLegacyFailedRows.single().status)

                // 3. Multi-segment messageId switch with tool card preserves timeline while completing cleanly.
                val (okRows, _) = runStewardScenario(legacyBoard = false) { agent, sid ->
                    agent.send(buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("method", "session/update")
                        putJsonObject("params") {
                            put("sessionId", sid)
                            putJsonObject("update") {
                                put("sessionUpdate", "tool_call")
                                put("toolCallId", "read-ok")
                                put("title", "read_file")
                                put("kind", "read")
                                put("status", "completed")
                                putJsonObject("rawInput") { put("AbsolutePath", "/tmp/b.txt") }
                                put("rawOutput", "file contents")
                            }
                        }
                    })
                    agent.update(sid, "第一段草稿", messageId = "m1")
                    agent.update(sid, "最终答复", messageId = "m2")
                    buildJsonObject { put("stopReason", "end_turn") }
                }
                assertEquals(CompanionEngine.STATUS_DONE, okRows.single().status)
                val okMessage = JsonInstant.decodeFromString(UIMessage.serializer(), okRows.single().message)
                assertTrue("Card timeline remains intact across messageId switches", okMessage.getTools().any { it.toolCallId == "read-ok" })
                assertTrue("Final segment text is present", okMessage.toText().contains("最终答复"))

                // 4. Safety warning followed by thought on new messageId MUST fail (not wash out to STATUS_DONE).
                val (thoughtWashedRows, _) = runStewardScenario(legacyBoard = false) { agent, sid ->
                    agent.update(sid, "$AGY_CONTENT_SAFETY_ERROR.", messageId = "m1")
                    agent.rawUpdate(
                        sid,
                        buildJsonObject {
                            put("sessionUpdate", "agent_thought_chunk")
                            put("messageId", "m2")
                            putJsonObject("content") {
                                put("type", "text")
                                put("text", "retrying")
                            }
                        },
                    )
                    buildJsonObject { put("stopReason", "end_turn") }
                }
                assertEquals(CompanionEngine.STATUS_FAILED, thoughtWashedRows.single().status)
            } finally {
                scope.cancel()
            }
        }

    @Test fun boardWorkerRecordsUsageBeforeCheckAgyThrowsOnWaitingFailure() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val recorderScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val txPool = Executors.newSingleThreadExecutor()
        try {
            withTimeout(30_000L) {
                val model = testChatModel()
                val assistant = Assistant(chatModelId = model.id)
                val cli = ConversationCliSession(agentId = CliAgent.AGY)
                val target = BoardAgyHost.Target(
                    workspaceId = "host",
                    generation = "1",
                    localBinding = "fixture",
                    agent = CliAgent.BUILT_IN.first { it.id == CliAgent.AGY },
                    cli = cli,
                )
                val agyInit = buildJsonObject {
                    putJsonObject("agentInfo") { put("name", "Antigravity"); put("version", "1.6.7") }
                    putJsonObject("agentCapabilities") {
                        putJsonObject("sessionCapabilities") { putJsonObject("close") {} }
                        putJsonObject("_meta") { putJsonObject("antigravity") { putJsonObject("systemPrompt") { put("append", true) } } }
                    }
                }
                val agent = FakeAgent(agyInit)
                val acp = agent.session(scope)
                val local = AcpLocalBridge().start()
                val stewardDao = InMemoryBoardStewardDAO()
                val host = BoardAgyHost(tempFolder.newFolder(), stewardDao, scope) { _, _ ->
                    object : BoardAgyHost.Process {
                        override val session = acp
                        override val bridge = local
                        override val isAlive = true
                        override suspend fun <T> operation(block: suspend () -> T): T = block()
                        override suspend fun close() { session.close() }
                    }
                }
                val conversationId = Uuid.random()
                val key = conversationId.toString()
                val boards = BoardRepository(InMemoryBoardDAO(), tempFolder.newFolder())
                val boardId = boards.createBoard("看板", BoardKind.CONVERSATION, key, BoardSettings()).id
                val context = FakeContext(tempFolder.newFolder())
                val settingsStore = detachedSettingsStore(
                    testSettings(model).copy(assistants = listOf(assistant), chatModelId = model.id),
                )
                val loop = testGenerationLoop(ScriptedProvider(ArrayDeque()), context)
                val usageDao = UsageTestDAO()
                val usageRecorder = UsageRecorder(usageDao, recorderScope)
                val worker = BoardWorker(
                    readGuide = { "" },
                    settingsStore = settingsStore,
                    repository = boards,
                    templates = BoardTemplates(context),
                    agent = BoardAgent(loop),
                    agyHost = host,
                    usageRecorder = usageRecorder,
                )

                val tasks = ConcurrentHashMap<String, WorkTask>()
                val attempts = ConcurrentHashMap<Pair<String, Int>, WorkAttempt>()
                val task = WorkTask(
                    id = "board-work-1", conversationId = key, operationKey = "board-work-1", requestHash = "h",
                    anchor = "a", role = "board", label = "board", backend = "AGY", contextKey = "",
                    payload = "", autoWake = true, independent = false, parentId = null, controlParentId = null,
                    inputId = "in", createdAt = 1L, status = WorkStatus.RUNNING, attempt = 1, lease = "lease-b",
                )
                tasks[task.id] = task
                attempts[task.id to 1] = WorkAttempt(task.id, 1, "lease-b", 1L)
                val workDao = Proxy.newProxyInstance(
                    WorkDAO::class.java.classLoader,
                    arrayOf(WorkDAO::class.java),
                ) { proxy, method, args ->
                    when (method.name) {
                        "get" -> tasks[args[0] as String]
                        "attempt" -> attempts[(args[0] as String) to (args[1] as Int)]
                        "update" -> {
                            when (val arg = args[0]) {
                                is WorkTask -> tasks[arg.id] = arg
                                is WorkAttempt -> attempts[arg.taskId to arg.attempt] = arg
                            }
                            Unit
                        }
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.firstOrNull()
                        "toString" -> "FakeWorkDAO"
                        else -> error("Unexpected WorkDAO.${method.name}")
                    }
                } as WorkDAO
                val dummySqlite = Proxy.newProxyInstance(
                    SupportSQLiteDatabase::class.java.classLoader,
                    arrayOf(SupportSQLiteDatabase::class.java),
                ) { _, _, _ -> null } as SupportSQLiteDatabase
                val dummyHelper = object : SupportSQLiteOpenHelper {
                    override val databaseName = "fake-board-work"
                    override fun setWriteAheadLoggingEnabled(enabled: Boolean) = Unit
                    override val writableDatabase = dummySqlite
                    override val readableDatabase = dummySqlite
                    override fun close() = Unit
                }
                val db = object : AppDatabase() {
                    override val transactionExecutor: Executor get() = txPool
                    @Volatile private var depth = 0
                    @Suppress("OVERRIDE_DEPRECATION") override fun beginTransaction() { depth++ }
                    @Suppress("OVERRIDE_DEPRECATION") override fun setTransactionSuccessful() = Unit
                    @Suppress("OVERRIDE_DEPRECATION") override fun endTransaction() { depth = (depth - 1).coerceAtLeast(0) }
                    override fun inTransaction() = depth > 0
                    override fun clearAllTables() = Unit
                    override fun createInvalidationTracker() = InvalidationTracker(this, emptyMap(), emptyMap(), "work_task")
                    override val openHelper = dummyHelper
                    override fun codexDialogDao() = error("unused")
                    override fun conversationDao() = error("unused")
                    override fun memoryDao() = error("unused")
                    override fun memoryConsolidationDao() = error("unused")
                    override fun genMediaDao() = error("unused")
                    override fun messageNodeDao() = error("unused")
                    override fun managedFileDao() = error("unused")
                    override fun noteDao() = error("unused")
                    override fun favoriteDao() = error("unused")
                    override fun workspaceDao() = error("unused")
                    override fun workspaceDeviceMountDao() = error("unused")
                    override fun workspaceRemoteConfigDao() = error("unused")
                    override fun workspaceSandboxConfigDao() = error("unused")
                    override fun subagentPresetLibraryDao() = error("unused")
                    override fun folderDao() = error("unused")
                    override fun operationReceiptDao() = error("unused")
                    override fun attachmentRetentionDao() = error("unused")
                    override fun translationHistoryDao() = error("unused")
                    override fun mediaCreationDao() = error("unused")
                    override fun characterDao() = error("unused")
                    override fun usageRecordDao() = error("unused")
                    override fun lanSyncDao() = error("unused")
                    override fun boardDao() = error("unused")
                    override fun boardStewardDao() = error("unused")
                    override fun workDao() = workDao
                    override fun distillDao() = error("unused")
                }
                val workRun = WorkRun(
                    ledger = WorkLedger(db),
                    task = task,
                    target = WorkTarget(branch = "b", authorization = "auth"),
                    config = CollaborationConfig(),
                    events = emptyList(),
                    delivery = null,
                    resuming = false,
                    current = { true },
                )
                WorkRun::class.java.getDeclaredField("waiting").apply { isAccessible = true }.setBoolean(workRun, true)

                try {
                    acp.initialize(isBuiltInAgy = true)
                    val job = BoardWorker.Job(
                        runId = Uuid.random().toString(),
                        conversationId = key,
                        assistantId = assistant.id,
                        boardId = boardId,
                        pathMessageIds = emptyList(),
                        baseRevisionId = null,
                        task = "更新状态",
                        withdrawn = { false },
                        agyTarget = target,
                    )
                    val deferred = scope.async {
                        withContext(workRun) { worker.run(job) }
                    }
                    val call = agent.next { it["method"] == JsonPrimitive("session/prompt") }
                    val sid = call.getValue("params").jsonObject.getValue("sessionId").jsonPrimitive.content
                    agent.update(sid, "$AGY_CONTENT_SAFETY_ERROR.", messageId = "step-1")
                    agent.reply(
                        call.getValue("id"),
                        buildJsonObject {
                            put("stopReason", "end_turn")
                            putJsonObject("usage") {
                                put("inputTokens", 40)
                                put("outputTokens", 10)
                                put("totalTokens", 50)
                            }
                        },
                    )
                    val closeReq = agent.next { it["method"] == JsonPrimitive("session/close") }
                    agent.reply(closeReq.getValue("id"))

                    val result = deferred.await()
                    assertEquals(BoardWorker.WorkerResult.Status.FAILED, result.status)
                    assertTrue("work.uncertain must be set when waiting + CONTENT_FILTER", workRun.uncertain)
                    assertEquals("CLI usage must be recorded BEFORE checkAgy throws", 1, usageDao.records.size)
                    assertEquals(40L, usageDao.records.single().promptTokens)
                    assertEquals(10L, usageDao.records.single().completionTokens)
                    assertEquals(50L, attempts[task.id to 1]?.tokens)
                } finally {
                    acp.close()
                    local.close()
                }
            }
        } finally {
            txPool.shutdownNow()
            recorderScope.cancel()
            scope.cancel()
        }
    }

    private companion object {
        /** bwrap and, through `--die-with-parent`, everything in its sandbox. */
        fun kill(process: Process) {
            process.destroyForcibly()
        }
    }

    private fun detachedSettingsStore(settings: Settings): SettingsStore {
        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val store = (unsafeField.get(null) as sun.misc.Unsafe).allocateInstance(SettingsStore::class.java) as SettingsStore
        SettingsStore::class.java.getDeclaredField("settingsFlow").apply { isAccessible = true }.set(store, MutableStateFlow(settings))
        return store
    }
}

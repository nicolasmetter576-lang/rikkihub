package me.rerere.rikkihub.data.board

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.FakeContext
import me.rerere.rikkihub.data.ai.ScriptedProvider
import me.rerere.rikkihub.data.ai.testChatModel
import me.rerere.rikkihub.data.ai.testGenerationLoop
import me.rerere.rikkihub.data.ai.testSettings
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpSession
import me.rerere.rikkihub.data.cli.AcpSessionManager
import me.rerere.rikkihub.data.cli.AgyGuardEvalContext
import me.rerere.rikkihub.data.cli.AgyGuardEvaluator
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.BridgeTool
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.entity.BoardStewardMessageEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.toSnapshot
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

package me.rerere.rikkihub.data.board

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.ui.SubagentMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.AutoCompressMode
import me.rerere.rikkihub.data.ai.CompressionConfig
import me.rerere.rikkihub.data.ai.FakeContext
import me.rerere.rikkihub.data.ai.ScriptedAttempt
import me.rerere.rikkihub.data.ai.ScriptedProvider
import me.rerere.rikkihub.data.ai.testChatModel
import me.rerere.rikkihub.data.ai.testGenerationLoop
import me.rerere.rikkihub.data.ai.testSettings
import me.rerere.rikkihub.data.ai.textStepScript
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.entity.BoardStewardEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardMessageEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.data.repository.BoardAwarenessSnapshot
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.service.CompressRequest
import me.rerere.rikkihub.service.CompressStatus
import me.rerere.rikkihub.service.CompressRejectedException
import me.rerere.rikkihub.service.canClearContext
import me.rerere.rikkihub.service.listContextRecords
import me.rerere.rikkihub.ui.components.message.tools.SubagentToolUI
import me.rerere.rikkihub.ui.components.message.tools.ToolUIRegistry
import me.rerere.rikkihub.ui.components.message.tools.subagentPromptArg
import me.rerere.rikkihub.ui.pages.chat.board.StewardDisplayItem
import me.rerere.rikkihub.ui.pages.chat.board.StewardHistory
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class StewardCompressionAndUiTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var dao: InMemoryBoardStewardDAO
    private lateinit var boards: BoardRepository
    private lateinit var model: Model
    private lateinit var assistant: Assistant
    private lateinit var conversationId: Uuid
    private lateinit var boardId: String
    private lateinit var provider: ScriptedProvider
    private lateinit var attempts: ArrayDeque<ScriptedAttempt>
    private lateinit var path: List<UIMessage>

    private val key get() = conversationId.toString()

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(Dispatchers.Default)
        dao = InMemoryBoardStewardDAO()
        boards = BoardRepository(InMemoryBoardDAO(), tempFolder.newFolder("boards"))
        // Small explicit context length so auto-compression threshold is easy to hit in unit tests.
        model = testChatModel().copy(
            contextLength = 12_000,
            abilities = listOf(ModelAbility.TOOL),
            type = ModelType.CHAT,
        )
        assistant = Assistant(chatModelId = model.id, maxTokens = 1024, contextMessageLimit = 2)
        conversationId = Uuid.random()
        boardId = boards.createBoard("冒险", BoardKind.CONVERSATION, key, BoardSettings()).id
        attempts = ArrayDeque()
        provider = ScriptedProvider(attempts)
        path = listOf(UIMessage.user("进入大厅"), UIMessage.assistant("大厅里有两座雕像。"))
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun steward(settingsTransform: (Settings) -> Settings = { it }): CompanionEngine {
        val base = testSettings(model).copy(assistants = listOf(assistant), chatModelId = model.id)
        val store = detachedSettingsStore(settingsTransform(base))
        val context = FakeContext(tempFolder.root)
        val loop = testGenerationLoop(provider, context)
        val templates = BoardTemplates(context)
        val worker = BoardWorker({ "" }, store, boards, templates, BoardAgent(loop))
        return CompanionEngine(
            filesDir = tempFolder.root,
            settingsStore = store,
            dao = dao,
            boards = boards,
            generationLoop = loop,
            worker = worker,
            templates = templates,
            appScope = AppScope(),
            mainChat = { id ->
                Conversation(id = id, assistantId = assistant.id, messageNodes = path.map { it.toMessageNode() })
            },
        )
    }

    private suspend fun CompanionEngine.settle() = withTimeout(10_000) { running.first { key !in it } }

    @Test
    fun historyAndOriginalJoinOnlyMarkedPartsOfOneRequestEvenAcrossCliRepliesAndPages() = runBlocking {
        val first = "  首段🌊 " + "上一行\n下一行".repeat(100) + "🪶末段  "
        val last = "独立问题🎯" + "文".repeat(250)
        val rows = mutableListOf<BoardStewardMessageEntity>()
        fun add(source: CompanionEngine.Source, body: String, turn: Long) {
            val request = CompanionEngine.StewardRow.Request(source, body, listOf(UIMessagePart.Image("local/image")))
            request.parts(83).forEachIndexed { index, part ->
                if (index > 0) {
                    rows += row(rows.size + 1L, CompanionEngine.KIND_STEWARD, UIMessage.assistant("收到")).copy(turnSeq = turn)
                }
                rows += part.entity(key, rows.size + 1L, turn, turn)
            }
        }
        add(CompanionEngine.Source.DIRECT_ROUTE, first, 1L)
        val split = rows.last().seq
        add(CompanionEngine.Source.STEWARD_VIEW, last, split + 1)
        val second = rows.last().seq
        add(CompanionEngine.Source.STEWARD_VIEW, "另一份独立原文", split + 1)
        dao.insertMessages(rows)
        val engine = steward()
        val history = StewardHistory(rows)
        assertEquals(rows.size, history.nodes.size)
        val shown = history.displayItems(emptyList())
        assertEquals(rows.count { it.kind == CompanionEngine.KIND_STEWARD }, shown.count { it is StewardDisplayItem.Reply })
        val requests = shown.filterIsInstance<StewardDisplayItem.UserRequest>()
        assertEquals(listOf(first, last, "另一份独立原文"), requests.map { it.original })
        assertEquals(listOf("local/image"), requests.first().images)
        for (seq in listOf(1L, 3L, split, second, rows.last().seq)) {
            val page = engine.historyPage(conversationId, seq + 1, 1)
            val message = JsonInstant.decodeFromString(UIMessage.serializer(), page.first.last().message)
            val request = requests.single { it.contains(message.id) }
            assertEquals(request.original, engine.historyOriginal(conversationId, seq, message.id.toString()))
            assertNull(engine.historyOriginal(Uuid.random(), seq, message.id.toString()))
            assertNull(engine.historyOriginal(conversationId, seq, Uuid.random().toString()))
        }
        assertNull(engine.historyOriginal(conversationId, 2, history.nodes[1].id.toString()))
    }

    @Test
    fun manualCompressClearAndRevokeWorkAndInvalidateAgySession() = runBlocking {
        val m1 = UIMessage.user("更新一")
        val m2 = UIMessage.assistant("回复一")
        val m3 = UIMessage.user("更新二")
        val m4 = UIMessage.assistant("回复二")
        dao.upsertSteward(BoardStewardEntity(conversationId = key, cliSession = """{"acpSessionId":"s1","promptHash":"h","serverName":"srv","hostKey":"k"}""", updatedAt = 1))
        dao.insertMessages(
            listOf(
                row(1, CompanionEngine.KIND_FEED, m1),
                row(2, CompanionEngine.KIND_STEWARD, m2, status = CompanionEngine.STATUS_DONE),
                row(3, CompanionEngine.KIND_FEED, m3),
                row(4, CompanionEngine.KIND_STEWARD, m4, status = CompanionEngine.STATUS_DONE),
            ),
        )

        val steward = steward()
        // Manual compress keeping the last 2 rows (seq 3, 4) -> checkpoint inserted at seq 5 with cutSeq = 3.
        attempts += textStepScript("[Summary of previous conversation]\n前情摘要")
        assertTrue(steward.compress(conversationId, CompressRequest(keepRecent = 2)).isSuccess)
        assertEquals("compressing invalidates stale agy session", "", dao.stewards.getValue(key).cliSession)

        val rowsAfterCompress = dao.getMessages(key)
        val cp = rowsAfterCompress.single { it.kind == CompanionEngine.KIND_CHECKPOINT }
        assertEquals(3L, cp.cutSeq)
        val virtual = steward.virtualConversation(conversationId, assistant.id, rowsAfterCompress)
        val records = listContextRecords(virtual.messageNodes)
        assertEquals(1, records.size)
        assertEquals(2, records.single().coveredMessageCount)
        assertTrue(canClearContext(virtual.messageNodes))

        // Clear context adds a second checkpoint at the tail; canClearContext becomes false.
        assertTrue(steward.clearContext(conversationId).isSuccess)
        val rowsAfterClear = dao.getMessages(key)
        val virtualAfterClear = steward.virtualConversation(conversationId, assistant.id, rowsAfterClear)
        assertEquals(2, listContextRecords(virtualAfterClear.messageNodes).size)
        assertFalse(canClearContext(virtualAfterClear.messageNodes))
        assertTrue("cleared history sends nothing before clear point", steward.assemble(rowsAfterClear).isEmpty())

        // Revoking the first checkpoint with cascade removes both checkpoints by persisted UUID and never touches regular rows.
        val firstCpId = records.single().nodeId
        val revoked = steward.revokeCheckpoints(conversationId, firstCpId, cascadeLater = true).getOrThrow()
        assertEquals(2, revoked.size)
        assertTrue(dao.getMessages(key).none { it.kind == CompanionEngine.KIND_CHECKPOINT })
        assertEquals(4, dao.getMessages(key).size)
    }

    @Test
    fun apiStewardAutoCompressesBeforeSendingAndProtectsCurrentTurn() = runBlocking {
        // Seed long prior history exceeding 30% of the 12,000-token window (~10,376 budget -> trigger at ~3,112 tokens).
        val longChunk = "这是一段很长的剧情对话内容，用来把总管历史撑过自动压缩阈值。".repeat(260)
        dao.upsertSteward(
            BoardStewardEntity(
                conversationId = key,
                fedPath = JsonInstant.encodeToString(
                    kotlinx.serialization.builtins.ListSerializer(StewardFeed.FedMessage.serializer()),
                    StewardFeed.fedPathOf(path),
                ),
                fedBoardId = boardId,
                updatedAt = 1,
            ),
        )
        dao.insertMessages(
            listOf(
                row(1, CompanionEngine.KIND_FEED, UIMessage.user(longChunk)),
                row(2, CompanionEngine.KIND_STEWARD, UIMessage.assistant("旧回复"), status = CompanionEngine.STATUS_DONE),
            ),
        )

        // First provider call is auto-compression summary; second is the steward's turn reply!
        attempts += textStepScript("[Summary of previous conversation]\n压缩后的前情")
        attempts += textStepScript("总管收到新请求")
        val steward = steward { s ->
            s.copy(
                compression = CompressionConfig(
                    mode = AutoCompressMode.AUTO,
                    triggerPercent = 30,
                    targetPercent = 20,
                    keepRecent = 1,
                    summaryTokens = 256,
                ),
            )
        }
        assertTrue(steward.request(conversationId, CompanionEngine.Source.STEWARD_VIEW, "请加上任务栏"))
        steward.settle()

        assertEquals(2, provider.streamMessages.size)
        val checkpoints = dao.getMessages(key).filter { it.kind == CompanionEngine.KIND_CHECKPOINT }
        assertEquals(1, checkpoints.size)
        val stewardTurnRequest = provider.streamMessages[1]
        val userPayload = stewardTurnRequest.last { it.role == MessageRole.USER }.toText()
        assertTrue("auto-compressed summary reaches this turn", "压缩后的前情" in userPayload)
        assertTrue("current claimed turn request is protected from compression", "请加上任务栏" in userPayload)
        assertFalse("compressed-away old chunk is not re-sent", longChunk in userPayload)
        val replyRow = dao.getMessages(key).last { it.kind == CompanionEngine.KIND_STEWARD }
        assertEquals(CompanionEngine.STATUS_DONE, replyRow.status)
    }

    @Test
    fun agyProtectsLongCurrentMaterialBeforeChoosingTheCompanionSession() {
        val high = ConversationCliSession(
            agentId = CliAgent.AGY, lastPromptTokens = 550000, lastPromptModel = "gemini-4-neon",
        )
        val material = "背景".repeat(24000)
        val chunks = CompanionEngine.buildAgyPromptGroups(listOf(CompanionEngine.StewardRow.Feed(material)), emptyList())
        assertEquals("144 KB is still a single prompt", 1, chunks.size)
        fun fresh(cli: ConversationCliSession, text: String) =
            CompanionEngine.needsFreshAgySession(cli, listOf(listOf(UIMessage.user(text))), 0, 190000)
        assertTrue(fresh(high, material))
        assertFalse(fresh(high.copy(lastPromptTokens = 1024), material))
        assertFalse(fresh(high, "x".repeat(65535)))
        assertTrue(fresh(high, "x".repeat(65536)))
        assertTrue(fresh(high.copy(lastPromptTokens = 490000), "x".repeat(84000)))
        assertFalse(fresh(high.copy(lastPromptTokens = null), material))
        val image = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image("file:///demo")))
        assertTrue(CompanionEngine.needsFreshAgySession(high.copy(lastPromptTokens = 450000), listOf(listOf(image)), 0, 190000))
        assertTrue(CompanionEngine.needsFreshAgySession(high, listOf(listOf(UIMessage.user("继续"))), 144000, 190000))
        val groups = List(2) { listOf(UIMessage.user("x".repeat(70000))) }
        assertTrue(CompanionEngine.needsFreshAgySession(high.copy(lastPromptTokens = 470000), groups, 0, 190000))
        assertFalse(CompanionEngine.needsFreshAgySession(high.copy(lastPromptTokens = 470000), groups.take(1), 0, 190000))
    }

    @Test
    fun agyPromptGroupsIsolateDirectCommandsAndKeepMaterialInOrder() {
        val feed = CompanionEngine.StewardRow.Feed("主会话新消息")
        val direct = CompanionEngine.Source.STEWARD_VIEW
        val ordinary = listOf(
            CompanionEngine.StewardRow.Request(direct, "/compact"),
            CompanionEngine.StewardRow.Request(CompanionEngine.Source.DIRECT_ROUTE, "/learn"),
            CompanionEngine.StewardRow.Request(CompanionEngine.Source.MAIN_TOOL, "/plan"),
            CompanionEngine.StewardRow.Request(direct, "/planX"),
            CompanionEngine.StewardRow.Request(direct, "/learn", listOf(UIMessagePart.Image("file:///demo"))),
        )
        val plan = CompanionEngine.StewardRow.Request(direct, "/plan 规划下一节")
        val note = CompanionEngine.StewardRow.Request(direct, "继续检查看板")
        val learn = CompanionEngine.StewardRow.Request(direct, "/learn")
        val groups = CompanionEngine.buildAgyPromptGroups(listOf(feed), ordinary + listOf(plan, note, learn))
        assertEquals(listOf(false, true, false, true), groups.map { it.second })
        assertEquals(listOf(feed) + ordinary + listOf(plan, note, learn), groups.flatMap { it.first })
    }

    @Test
    fun summaryMaterialsExcludeLocalCommandsDeniedPayloadsAndReasoning() {
        val local = UIMessagePart.Tool(
            toolCallId = "local", toolName = "shell", input = "local_input", output = listOf(UIMessagePart.Text("local_output")),
            metadata = buildJsonObject { putJsonObject(AcpParts.META_KEY) { put("local", true) } },
        )
        val denied = UIMessagePart.Tool(
            toolCallId = "read", toolName = "read_file", input = "private_arguments",
            approvalState = ToolApprovalState.Denied("private_reason"),
            output = listOf(UIMessagePart.Text("not_a_real_result")),
        )
        val messages = listOf(
            UIMessage.user("!do_not_send"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(local)),
            UIMessage.user("保留原话"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
                denied, UIMessagePart.Reasoning("private_thought"), UIMessagePart.Text("保留结论"),
            )),
        )
        val body = AgySummary.materials(messages.map { it.toMessageNode() }).joinToString()
        assertTrue("retained user and visible assistant text", "保留原话" in body && "保留结论" in body)
        assertTrue("retained outcome only", "read_file: denied" in body)
        listOf("do_not_send", "local_", "private_", "not_a_real_result").forEach { assertFalse(it, it in body) }
    }

    @Test
    fun aRetainedHistoryReadDoesNotRecreateTheCompactedMessages() {
        val steward = steward()
        val call = UIMessagePart.Tool(
            toolCallId = "history",
            toolName = "acp_read_file",
            input = """{"Path":"old.md"}""",
            output = listOf(UIMessagePart.Text("RETIRED_CONTENT")),
            metadata = buildJsonObject {
                putJsonObject(AcpParts.META_KEY) { put("status", "completed") }
            },
        )
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(call, UIMessagePart.Text("近期结论")))
        val reply = row(8, CompanionEngine.KIND_STEWARD, message, CompanionEngine.STATUS_DONE)
        val before = listOf(row(7, CompanionEngine.KIND_USER, UIMessage.user("阅读历史")), reply)
        val cp = row(9, CompanionEngine.KIND_CHECKPOINT, UIMessage.user("阶段摘要")).copy(cutSeq = 7)
        assertTrue("before compression", "RETIRED_CONTENT" in steward.renderHistory(before))
        val history = steward.renderHistory(before, cp.seq)
        assertTrue("retain reply text and tool outcome", "近期结论" in history && "completed" in history)
        assertFalse("strip earlier file output from rebuilt agy history", "RETIRED_CONTENT" in history)
        val api = steward.assemble(before + cp)
        assertTrue("API switch keeps summary", "阶段摘要" in api.first().toText())
        assertTrue("API switch removes the same stale output", api.last().getTools().isEmpty())
        assertTrue("stored data and undo unaffected", "RETIRED_CONTENT" in steward.renderHistory(before))
    }

    @Test
    fun discardedReviewAndConcurrentRoleChangeDoNotCommit() = runBlocking {
        val rows = listOf(row(1, CompanionEngine.KIND_FEED, UIMessage.user("旧问")),
            row(2, CompanionEngine.KIND_STEWARD, UIMessage.assistant("旧答"), CompanionEngine.STATUS_DONE))
        dao.insertMessages(rows)
        val steward = steward()
        suspend fun awaiting() = withTimeout(10_000) {
            steward.compressStates.first { it[key]?.status == CompressStatus.AWAITING_REVIEW }.getValue(key)
        }
        attempts += textStepScript("草稿 A")
        val cancelled = async { steward.compress(conversationId, CompressRequest(review = true), operationId = "first") }
        val first = awaiting()
        assertFalse(steward.cancelCompression(conversationId, "different"))
        assertTrue(steward.reviewCompression(conversationId, first.startedAt, null))
        assertTrue(cancelled.await().isFailure)
        assertEquals(rows, dao.getMessages(key))
        attempts += textStepScript("草稿 B")
        val pending = async { steward.compress(conversationId, CompressRequest(review = true), operationId = "second") }
        val second = awaiting()
        path = path + UIMessage.user("branch changed")
        assertTrue(steward.reviewCompression(conversationId, second.startedAt, "edited"))
        assertTrue(pending.await().exceptionOrNull() is CompressRejectedException)
        assertEquals(rows, dao.getMessages(key))
    }

    @Test
    fun acceptedReviewCommitsOnlyOnceAndInvalidatesSavedSession() = runBlocking {
        dao.upsertSteward(BoardStewardEntity(conversationId = key, cliSession = "previous", updatedAt = 1))
        dao.insertMessages(listOf(
            row(1, CompanionEngine.KIND_FEED, UIMessage.user("提问")),
            row(2, CompanionEngine.KIND_STEWARD, UIMessage.assistant("答复"), CompanionEngine.STATUS_DONE),
        ))
        val steward = steward()
        attempts += textStepScript("审核前")
        val pending = async { steward.compress(conversationId, CompressRequest(review = true), operationId = "dedup") }
        val state = withTimeout(10_000) {
            steward.compressStates.first { it[key]?.status == CompressStatus.AWAITING_REVIEW }.getValue(key)
        }
        assertTrue(steward.reviewCompression(conversationId, state.startedAt, "已审核"))
        pending.await().getOrThrow()
        steward.compress(conversationId, CompressRequest(), operationId = "dedup").getOrThrow()
        val cp = dao.getMessages(key).single { it.kind == CompanionEngine.KIND_CHECKPOINT }
        assertEquals("已审核", JsonInstant.decodeFromString(UIMessage.serializer(), cp.message).toText())
        assertEquals("", dao.getSteward(key)?.cliSession)
        assertEquals(1, provider.streamMessages.size)
    }

    @Test
    fun stewardFeedIsPathFedCatchesInPlaceEditsAndAcceptsToolOnlyReplies() {
        val user = UIMessage.user("掷骰")
        val toolOnly = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(toolCallId = "t1", toolName = "board_request", input = """{"message":"hi"}""", output = listOf(UIMessagePart.Text("ok")))),
        )
        val initialPath = listOf(user, toolOnly)
        assertTrue("tool-only reply has visible tail", StewardFeed.hasVisibleTail(initialPath))
        val fed = StewardFeed.fedPathOf(initialPath)
        assertTrue(StewardFeed.isPathFed(fed, initialPath))

        // Same IDs, edited content -> fingerprint changes -> no longer up to date.
        val edited = toolOnly.copy(parts = listOf(UIMessagePart.Text("改写后的正文")))
        assertFalse(StewardFeed.isPathFed(fed, listOf(user, edited)))

        val reasoningOnly = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Reasoning("思考")))
        assertFalse(StewardFeed.hasVisibleTail(listOf(user, reasoningOnly)))
    }

    @Test
    fun boardRepositoryCachedAwarenessTracksOnlyAffectedBoards() = runBlocking {
        val convA = Uuid.random().toString()
        val convB = Uuid.random().toString()
        val asstA = Uuid.random().toString()
        val asstB = Uuid.random().toString()
        val bA = boards.createBoard("A", BoardKind.CONVERSATION, convA, BoardSettings(mainAware = true)).id

        val snapA = boards.snapshotAwareness(convA, asstA)
        val snapB = boards.snapshotAwareness(convB, asstB)
        assertEquals(BoardAwarenessSnapshot(bA, true), snapA)
        assertEquals(BoardAwarenessSnapshot(null, true), snapB)

        // Creating an unrelated persistent board in the library must not change either conversation's cached awareness.
        boards.createBoard("LibraryBoard", BoardKind.PERSISTENT, null, BoardSettings(mainAware = false))
        assertEquals(snapA, boards.cachedAwareness(convA, asstA))
        assertEquals(snapB, boards.cachedAwareness(convB, asstB))

        // Toggling mainAware on board A invalidates A but leaves B untouched.
        boards.updateSettings(bA) { it.copy(mainAware = false) }
        assertNotEquals(snapA, boards.cachedAwareness(convA, asstA))
        assertEquals(BoardAwarenessSnapshot(bA, false), boards.cachedAwareness(convA, asstA))
        assertEquals(snapB, boards.cachedAwareness(convB, asstB))
    }

    @Test
    fun toolUiPrioritizesSubagentMetadataOverAcpPrefixAndExtractsNestedTask() {
        val acpDispatch = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "${AcpParts.TOOL_PREFIX}call_mcp_tool",
            input = """{"ServerName":"rikkihub-steward-12345678","ToolName":"rk__board_dispatch","Arguments":"{\"task\":\"更新主角血量\"}"}""",
            metadata = SubagentMetadata(status = "ok", summary = "已更新", logPath = "/subagent_runs/r1.json").toMetadata(),
        )
        assertSame(SubagentToolUI, ToolUIRegistry.resolve(acpDispatch))
        assertSame(SubagentToolUI, ToolUIRegistry.resolve(BuiltinToolIds.BOARD_DISPATCH))
        assertEquals("更新主角血量", subagentPromptArg(JsonInstant.parseToJsonElement(acpDispatch.input)))

        val apiDispatchInput = buildJsonObject { put("task", "新增地图面板") }
        assertEquals("新增地图面板", subagentPromptArg(apiDispatchInput))
    }

    @Test
    fun stewardDisplayItemsPlaceCheckpointsAtCutSeqAndRespectTerminalStatusOverOverlay() {
        val m1 = UIMessage.user("旧更新")
        val m2 = UIMessage.assistant("旧回复")
        val m3 = UIMessage.user("新更新")
        val m4 = UIMessage.assistant("最终落库回复")
        val cp = UIMessage.user("摘要")
        val rows = listOf(
            row(1, CompanionEngine.KIND_FEED, m1),
            row(2, CompanionEngine.KIND_STEWARD, m2, status = CompanionEngine.STATUS_DONE),
            row(3, CompanionEngine.KIND_FEED, m3),
            row(4, CompanionEngine.KIND_STEWARD, m4, status = CompanionEngine.STATUS_DONE),
            BoardStewardMessageEntity(
                conversationId = key,
                seq = 5,
                kind = CompanionEngine.KIND_CHECKPOINT,
                cutSeq = 3,
                message = JsonInstant.encodeToString(UIMessage.serializer(), cp),
                createdAt = 5,
            ),
        )
        val staleOverlay = 4L to UIMessage.assistant("过期流式草稿")
        val items = StewardHistory(rows).displayItems(emptyList())
        assertEquals(5, items.size)
        assertTrue("checkpoint placed logically before seq 3", items[2] is StewardDisplayItem.Checkpoint)
        val reply = (items[4] as StewardDisplayItem.Reply).withLiveReply { staleOverlay }
        assertEquals("terminal DB row beats stale overlay", "最终落库回复", reply.message.toText())

        // While RUNNING, live overlay takes precedence.
        val runningRows = rows.map { if (it.seq == 4L) it.copy(status = CompanionEngine.STATUS_RUNNING) else it }
        val runningItems = StewardHistory(runningRows).displayItems(emptyList())
        val runningReply = (runningItems[4] as StewardDisplayItem.Reply).withLiveReply { staleOverlay }
        assertEquals("过期流式草稿", runningReply.message.toText())
    }

    private fun row(seq: Long, kind: String, message: UIMessage, status: String? = null) = BoardStewardMessageEntity(
        conversationId = key,
        seq = seq,
        kind = kind,
        status = status,
        turnSeq = seq,
        message = JsonInstant.encodeToString(UIMessage.serializer(), message),
        createdAt = seq,
    )

    private fun detachedSettingsStore(settings: Settings): SettingsStore {
        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val store = (unsafeField.get(null) as sun.misc.Unsafe).allocateInstance(SettingsStore::class.java) as SettingsStore
        SettingsStore::class.java.getDeclaredField("settingsFlow").apply { isAccessible = true }.set(store, MutableStateFlow(settings))
        return store
    }
}

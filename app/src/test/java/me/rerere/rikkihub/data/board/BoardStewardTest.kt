package me.rerere.rikkihub.data.board

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.EmbeddingGenerationParams
import me.rerere.ai.provider.EmbeddingGenerationResult
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.FakeContext
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.ScriptedAttempt
import me.rerere.rikkihub.data.ai.ScriptedProvider
import me.rerere.rikkihub.data.ai.testChatModel
import me.rerere.rikkihub.data.ai.testGenerationLoop
import me.rerere.rikkihub.data.ai.testSettings
import me.rerere.rikkihub.data.ai.textStepScript
import me.rerere.rikkihub.data.ai.toolStepScript
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.entity.BoardStewardEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardMailEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardMessageEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.uuid.Uuid

class BoardStewardTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val model = testChatModel()
    private val assistant = Assistant(chatModelId = model.id)
    private var collaboration: CollaborationConfig? = null
    private val conversationId = Uuid.random()
    private val key = conversationId.toString()
    private var path = listOf(UIMessage.user("我推开门"), UIMessage.assistant("门后是一座大厅"))
    private lateinit var boards: BoardRepository
    private lateinit var boardId: String
    private val dao = InMemoryBoardStewardDAO()
    private val attempts = ArrayDeque<ScriptedAttempt>()
    private val provider = ScriptedProvider(attempts)

    @Before fun setUp() {
        Dispatchers.setMain(Dispatchers.Default)
        boards = BoardRepository(InMemoryBoardDAO(), tempFolder.newFolder("boards"))
        boardId = runBlocking { boards.createBoard("冒险", BoardKind.CONVERSATION, key, BoardSettings()).id }
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun steward(
        chatProvider: Provider<ProviderSetting> = provider,
        configure: (me.rerere.rikkihub.data.datastore.Settings) -> me.rerere.rikkihub.data.datastore.Settings = { it },
    ): CompanionEngine {
        val context = FakeContext(tempFolder.root)
        val settingsStore = detachedSettingsStore(configure(testSettings(model).copy(assistants = listOf(assistant), chatModelId = model.id)))
        val loop = testGenerationLoop(chatProvider, context)
        val templates = BoardTemplates(context)
        return CompanionEngine(
            filesDir = tempFolder.root,
            settingsStore = settingsStore,
            dao = dao,
            boards = boards,
            generationLoop = loop,
            worker = BoardWorker({ File("src/main/assets/board/guide.md").readText() }, settingsStore, boards, templates, BoardAgent(loop)),
            templates = templates,
            appScope = AppScope(),
            mainChat = { id ->
                Conversation(id = id, assistantId = assistant.id, messageNodes = path.map { it.toMessageNode() },
                    collaborationOverride = collaboration)
            },
        )
    }

    private suspend fun CompanionEngine.settle() = withTimeout(20_000) {
        delay(50)
        running.first { key !in it }
    }

    private fun rows(kind: String) = dao.messages.values.filter { it.kind == kind }

    private fun UIMessage.toolOutput(name: String) =
        parts.filterIsInstance<UIMessagePart.Tool>().first { it.toolName == name }.output.filterIsInstance<UIMessagePart.Text>().joinToString { it.text }

    private fun decode(row: BoardStewardMessageEntity) = JsonInstant.decodeFromString(UIMessage.serializer(), row.message)

    @Test fun aTurnFeedsTheChatWritesALetterAndMovesTheCursor() = runBlocking {
        attempts += toolStepScript("c1", BuiltinToolIds.BOARD_MESSAGE_MAIN, """{"message":"大厅里有一个守卫"}""")
        attempts += textStepScript("好")
        val steward = steward()
        steward.onMainTurnSettled(conversationId)
        steward.settle()

        val feed = rows(CompanionEngine.KIND_FEED).single()
        val fed = decode(feed).toText()
        assertTrue(fed, fed.startsWith("当前看板「冒险」：未锁定；「主会话知道看板」已打开。"))
        assertTrue(fed, fed.contains("[第 1 条 · 用户]\n我推开门") && fed.contains("[第 2 条 · 助手]\n门后是一座大厅"))
        val reply = rows(CompanionEngine.KIND_STEWARD).single()
        assertEquals(CompanionEngine.STATUS_DONE, reply.status)
        assertEquals(feed.seq, reply.turnSeq)
        assertTrue(decode(reply).toolOutput(BuiltinToolIds.BOARD_MESSAGE_MAIN).startsWith("已记下"))
        assertEquals(listOf("$key:${feed.seq}:0" to "大厅里有一个守卫"), dao.mail.values.map { it.id to it.text })
        assertEquals(path.map { it.id.toString() }, fedIds(dao.stewards.getValue(key)))
        // The model got the system prompt and one user message for the turn.
        assertEquals(listOf(MessageRole.USER), provider.streamMessages.first().filter { it.role != MessageRole.SYSTEM }.map { it.role })
    }

    @Test fun theStewardsTextsFollowTheToolOverridesAndThePromptTemplate() = runBlocking {
        attempts += textStepScript("好")
        val steward = steward { settings ->
            settings.copy(
                promptTemplateId = PromptRegistry.ORIGINAL_ZH,
                toolOverrides = mapOf(
                    BuiltinToolIds.BOARD_DISPATCH to ToolOverride(name = "send_worker", description = "自定义派活说明"),
                    BuiltinToolIds.BOARD_STEWARD_SYSTEM to ToolOverride(systemPrompt = "你管看板，派活用 `{{tool_prefix}}board_dispatch`。"),
                ),
            )
        }
        steward.onMainTurnSettled(conversationId)
        steward.settle()

        val tools = provider.streamParams.first().tools.associateBy { it.name }
        assertEquals("names stay fixed: the steward's tools are found by name", setOf(BuiltinToolIds.BOARD_MESSAGE_MAIN, BuiltinToolIds.BOARD_DISPATCH), tools.keys)
        assertEquals("自定义派活说明", tools.getValue(BuiltinToolIds.BOARD_DISPATCH).description)
        assertTrue(tools.getValue(BuiltinToolIds.BOARD_MESSAGE_MAIN).description.startsWith("给主会话的 AI 写一封信"))
        val system = provider.streamMessages.first().first { it.role == MessageRole.SYSTEM }.toText()
        assertTrue(system, system.startsWith("你管看板，派活用 `board_dispatch`。"))
        assertTrue("the board's own part still follows the override", system.contains("本看板：「冒险」"))
    }

    @Test fun theMainChatsRequestToolAndTheWorkerPromptUseTheSameTexts() {
        val roleplay = PromptTexts.of(PromptRegistry.data.builtins.getValue(PromptRegistry.ROLEPLAY_ZH), PromptRegistry.data, "Mika")
        val request = CompanionEngine.requestTool(mapOf(BuiltinToolIds.BOARD_REQUEST to ToolOverride(name = "ask_board")), roleplay) { true }
        assertEquals(BuiltinToolIds.BOARD_REQUEST, request.name)
        assertTrue(request.description, request.description.startsWith("我可以给看板总管发消息"))
        assertTrue(
            "the shipped default is English",
            CompanionEngine.requestTool(emptyMap(), PromptTexts.ORIGINAL_EN) { true }.description.startsWith("Send a message to the board's steward"),
        )

        val worker = BoardPrompt.workerSystem(
            "指南正文",
            BoardSettings(instructions = "地图用六边形"),
            toolPrefix = "rk__",
            overrides = mapOf(BuiltinToolIds.BOARD_WORKER_SYSTEM to ToolOverride(systemPrompt = "只用 `{{tool_prefix}}board_get` 看看板。")),
        )
        assertTrue(worker, worker.startsWith("只用 `rk__board_get` 看看板。"))
        assertTrue("the guide and the user's instructions follow the prompt", worker.contains("指南正文") && worker.contains("地图用六边形"))
        val english = BoardPrompt.workerSystem("", BoardSettings())
        assertTrue(english, english.startsWith("The board steward has sent you") && "`board_map_units`" in english)
    }

    @Test fun aSecondWakeWithNothingNewDoesNotCallTheModel() = runBlocking {
        attempts += textStepScript("收到")
        val steward = steward()
        steward.onMainTurnSettled(conversationId)
        steward.settle()
        steward.onMainTurnSettled(conversationId)
        steward.settle()
        assertEquals(1, provider.streamAttempts.size)
        assertEquals(1, rows(CompanionEngine.KIND_STEWARD).size)
    }

    @Test fun requestsAreStoredBeforeTheyAreAcknowledged() = runBlocking {
        attempts += textStepScript("好的")
        val steward = steward()
        dao.failInbox = true
        assertFalse("an unsaved chat's request is refused, not dropped silently", steward.request(conversationId, CompanionEngine.Source.MAIN_TOOL, "x"))
        assertTrue(dao.inbox.isEmpty())
        dao.failInbox = false
        assertTrue(steward.request(conversationId, CompanionEngine.Source.MAIN_TOOL, "把守卫画上去"))
        steward.settle()
        assertEquals("把守卫画上去", decode(rows(CompanionEngine.KIND_USER).single()).toText())
        val sent = provider.streamMessages.first().last { it.role == MessageRole.USER }.toText()
        assertTrue("the model is told who asked", sent.endsWith("[主会话的后台委托，可独立处理]\n把守卫画上去"))
        assertTrue("claimed requests leave the inbox", dao.inbox.isEmpty())
    }

    @Test fun withoutAUsableModelNothingIsClaimed() = runBlocking {
        boards.updateSettings(boardId) { it.copy(stewardModelId = Uuid.random().toString()) }
        val steward = steward()
        steward.request(conversationId, CompanionEngine.Source.STEWARD_VIEW, "在吗")
        steward.settle()
        assertEquals(1, dao.inbox.size)
        assertTrue(dao.messages.isEmpty())
        assertNull(dao.stewards[key])
        assertEquals(CollaborationStatus(null).modelMissing, steward.problems.value.getValue(key))
    }

    @Test fun aFailedClaimLeavesInboxAndCursorForTheNextTurn() = runBlocking {
        attempts += textStepScript("好")
        val steward = steward()
        dao.failClaim = true
        steward.request(conversationId, CompanionEngine.Source.STEWARD_VIEW, "第一条")
        steward.settle()
        assertEquals(1, dao.inbox.size)
        assertTrue(dao.messages.isEmpty())
        assertNull(dao.stewards[key])

        steward.request(conversationId, CompanionEngine.Source.STEWARD_VIEW, "第二条")
        steward.settle()
        assertEquals(listOf("第一条", "第二条"), rows(CompanionEngine.KIND_USER).map { decode(it).toText() })
        assertTrue(dao.inbox.isEmpty())
    }

    private fun holdingProvider(started: CompletableDeferred<Unit>) =
        object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult =
                error("unused")
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                started.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
            override suspend fun generateEmbedding(providerSetting: ProviderSetting, params: EmbeddingGenerationParams): EmbeddingGenerationResult =
                error("unused")
        }

    @Test fun failedSaveAndPreferenceChangesKeepTheLiveTurnAndItsQueue() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val engine = steward(holdingProvider(started))
        try {
            engine.request(conversationId, CompanionEngine.Source.STEWARD_VIEW, "active")
            withTimeout(10_000) { started.await() }
            engine.request(conversationId, CompanionEngine.Source.STEWARD_VIEW, "queued")
            val failure = runCatching {
                withTimeout(5_000) {
                    engine.changeConfiguration(conversationId) { throw MutationConflictException("stale selection") }
                }
            }.exceptionOrNull()
            assertTrue(failure is MutationConflictException)
            assertTrue(key in engine.running.value)
            withTimeout(5_000) {
                engine.changeConfiguration(conversationId) {
                    collaboration = CollaborationConfig(autoFollow = false, instructions = "next turn", autoContinue = true,
                        overrideFields = setOf("autoFollow", "instructions", "autoContinue"))
                }
            }
            assertTrue(key in engine.running.value)
            assertEquals(listOf("queued"), dao.inbox.values.map { it.text })
            assertEquals(1, rows(CompanionEngine.KIND_STEWARD).size)
        } finally {
            engine.stop(conversationId)
        }
    }

    @Test fun stoppingSavesTheTurnAsStoppedAndKeepsUnclaimedRequests() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val steward = steward(holdingProvider(started))
        steward.request(conversationId, CompanionEngine.Source.STEWARD_VIEW, "开始")
        withTimeout(10_000) { started.await() }
        steward.request(conversationId, CompanionEngine.Source.STEWARD_VIEW, "排队中")
        steward.stop(conversationId)
        assertEquals(CompanionEngine.STATUS_STOPPED, rows(CompanionEngine.KIND_STEWARD).single().status)
        assertEquals(listOf("排队中"), dao.inbox.values.map { it.text })
        assertFalse(key in steward.running.value)
    }

    @Test fun aTurnLeftRunningIsInterruptedWithItsDispatchResultFromTheLog() = runBlocking {
        dao.upsertSteward(BoardStewardEntity(conversationId = key, fedBoardId = boardId, updatedAt = 0))
        val dispatch = UIMessagePart.Tool(
            toolCallId = "d1",
            toolName = BuiltinToolIds.BOARD_DISPATCH,
            input = "{}",
            metadata = buildJsonObject { put(CompanionEngine.RUN_ID_KEY, "run-1") },
        )
        val lost = dispatch.copy(toolCallId = "d2", metadata = buildJsonObject { put(CompanionEngine.RUN_ID_KEY, "run-2") })
        val letter = UIMessagePart.Tool(toolCallId = "m1", toolName = BuiltinToolIds.BOARD_MESSAGE_MAIN, input = "{}")
        dao.upsertMessage(
            BoardStewardMessageEntity(
                conversationId = key,
                seq = 2,
                kind = CompanionEngine.KIND_STEWARD,
                status = CompanionEngine.STATUS_RUNNING,
                turnSeq = 1,
                message = JsonInstant.encodeToString(UIMessage.serializer(), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(dispatch, lost, letter))),
                createdAt = 0,
            ),
        )
        File(boards.assetDir(boardId), ".log").apply { mkdirs() }.resolve("1-abcd.json").writeText(
            JsonInstant.encodeToString(
                BoardLogEntry.serializer(),
                BoardLogEntry(startedAt = 1, conversationId = key, replyId = "", outcome = BoardLogEntry.Outcome.APPLIED, ops = 3, runId = "run-1"),
            ),
        )
        steward()
        val row = withTimeout(10_000) {
            while (dao.messages.values.single().status == CompanionEngine.STATUS_RUNNING) delay(20)
            dao.messages.values.single()
        }
        assertEquals(CompanionEngine.STATUS_INTERRUPTED, row.status)
        val message = decode(row)
        val outputs = message.parts.filterIsInstance<UIMessagePart.Tool>().associate { it.toolCallId to (it.output.single() as UIMessagePart.Text).text }
        assertEquals("维护会话已提交 3 项改动，报告未能取回。", outputs["d1"])
        assertEquals("维护会话被中断，未提交。", outputs["d2"])
        assertTrue(outputs.getValue("m1").contains("中断"))
    }

    @Test fun lettersGoOnlyWithTheirBoardAndNeverTwice() = runBlocking {
        val steward = steward()
        fun mail(id: String, board: String) = BoardStewardMailEntity(id = id, conversationId = key, boardId = board, text = "信$id", createdAt = id.length.toLong())
        dao.upsertMail(mail("a", boardId))
        dao.upsertMail(mail("b", "another-board"))
        dao.upsertMail(mail("c", boardId))
        // "c" was frozen into a saved message before the app was killed, so it was never marked.
        val carrier = UIMessage(
            role = MessageRole.USER,
            parts = StewardRecord.attach(listOf(UIMessagePart.Text("上一条")), StewardLetters(listOf(StewardLetters.Letter("c", "信c")))),
        )
        path = path + carrier
        val conversation = Conversation(id = conversationId, assistantId = assistant.id, messageNodes = path.map { it.toMessageNode() })

        val letters = steward.lettersFor(conversation)!!
        assertEquals(listOf("a"), letters.letters.map { it.id })
        assertEquals(BoardStewardMailEntity.DISCARDED, dao.mail.getValue("b").deliveredMessageId)
        assertEquals(carrier.id.toString(), dao.mail.getValue("c").deliveredMessageId)

        val sent = Uuid.random()
        steward.markDelivered(letters, sent)
        assertEquals(sent.toString(), dao.mail.getValue("a").deliveredMessageId)
        assertNull(steward.lettersFor(conversation))

        dao.upsertMail(mail("d", boardId))
        boards.updateSettings(boardId) { it.copy(mainAware = false) }
        assertNull("a main chat that does not know the board gets no letters", steward.lettersFor(conversation))
        assertNull(dao.mail.getValue("d").deliveredMessageId)
    }

    @Test fun aWorkersCommitIsCheckedInsideTheWriteLock() = runBlocking {
        val ops = listOf(BoardOp.StateMerge(buildJsonObject { put("hp", 5) }))
        fun job(withdrawn: Boolean = false) = BoardWorker.Job(
            runId = "r", conversationId = key, assistantId = assistant.id, boardId = boardId,
            pathMessageIds = path.map { it.id.toString() }, baseRevisionId = null, task = "", withdrawn = { withdrawn },
        )
        val withdrawn = BoardWorker.commitOps(boards, job(withdrawn = true), ops)
        assertEquals(WorkerCommit.Refused(WorkerCommit.Refusal.WITHDRAWN), withdrawn)

        boards.setLocked(boardId, true)
        assertEquals(WorkerCommit.Refused(WorkerCommit.Refusal.LOCKED), BoardWorker.commitOps(boards, job(), ops))
        boards.setLocked(boardId, false)

        val other = boards.createBoard("另一块", BoardKind.PERSISTENT, null, BoardSettings())
        boards.bindConversation(key, other.id)
        assertEquals(WorkerCommit.Refused(WorkerCommit.Refusal.BOARD_SWITCHED), BoardWorker.commitOps(boards, job(), ops))
        boards.bindConversation(key, boardId)

        val committed = BoardWorker.commitOps(boards, job(), ops) as WorkerCommit.Committed
        assertNull(committed.baseRevisionId)
        assertEquals(JsonPrimitive(5), committed.revision.toSnapshotState()["hp"])
    }

    @Test fun theStewardIsToldTheDispatchStatusAndReport() {
        fun result(status: BoardWorker.WorkerResult.Status, report: String = "", ops: Int = 0, error: String? = null) =
            BoardWorker.WorkerResult("r", status, report, emptyList(), ops, emptyList(), error = error)
        assertEquals("[已提交 3 项改动]\n加了守卫的卡片", CompanionEngine.dispatchReport(result(BoardWorker.WorkerResult.Status.COMMITTED, "加了守卫的卡片", 3)))
        assertEquals("[已提交 2 项改动]\n维护会话没有给出报告。", CompanionEngine.dispatchReport(result(BoardWorker.WorkerResult.Status.COMMITTED, ops = 2)))
        assertEquals("[没有改动]", CompanionEngine.dispatchReport(result(BoardWorker.WorkerResult.Status.NO_CHANGE)))
        assertEquals("[看板已锁定，改动未提交]\n想改血量", CompanionEngine.dispatchReport(
            result(BoardWorker.WorkerResult.Status.REJECTED, "想改血量", error = "看板已锁定，改动未提交"),
        ))
        assertEquals("[已取消]", CompanionEngine.dispatchReport(result(BoardWorker.WorkerResult.Status.CANCELLED)))
    }

    @Test fun historyStartsAtTheLatestCheckpointAndJoinsATurnsUserRows() {
        val steward = steward()
        fun row(seq: Long, kind: String, message: UIMessage, cutSeq: Long? = null) = BoardStewardMessageEntity(
            conversationId = key, seq = seq, kind = kind, cutSeq = cutSeq,
            message = JsonInstant.encodeToString(UIMessage.serializer(), message), createdAt = 0,
        )
        val unanswered = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(toolCallId = "t", toolName = BuiltinToolIds.BOARD_DISPATCH, input = "{}")),
        )
        val rows = listOf(
            row(1, CompanionEngine.KIND_FEED, UIMessage.user("旧的更新")),
            row(2, CompanionEngine.KIND_STEWARD, UIMessage.assistant("旧的回复")),
            row(3, CompanionEngine.KIND_FEED, UIMessage.user("更新一")),
            row(4, CompanionEngine.KIND_STEWARD, unanswered),
            row(5, CompanionEngine.KIND_CHECKPOINT, UIMessage.user("前情摘要"), cutSeq = 3),
            row(6, CompanionEngine.KIND_FEED, UIMessage.user("更新二")),
            row(7, CompanionEngine.KIND_USER, UIMessage.user("用户的话")),
        )
        val history = steward.assemble(rows)
        assertEquals(listOf("前情摘要\n\n更新一", "", "更新二\n\n用户的话"), history.map { it.toText() })
        val answered = history[1].parts.single() as UIMessagePart.Tool
        assertTrue("an interrupted call is answered", answered.isExecuted)

        val cleared = steward.assemble(rows.dropLast(2) + row(5, CompanionEngine.KIND_CHECKPOINT, UIMessage.user(""), cutSeq = 4))
        assertEquals("a clear point sends nothing before it", listOf(""), cleared.map { it.toText() })
    }

    private fun fedIds(steward: BoardStewardEntity) = JsonInstant.decodeFromString(
        kotlinx.serialization.builtins.ListSerializer(StewardFeed.FedMessage.serializer()),
        steward.fedPath,
    ).map { it.id }

    private fun me.rerere.rikkihub.data.db.entity.BoardRevisionEntity.toSnapshotState() =
        JsonInstant.decodeFromString(kotlinx.serialization.json.JsonObject.serializer(), state)

    private fun detachedSettingsStore(settings: me.rerere.rikkihub.data.datastore.Settings): SettingsStore {
        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val store = (unsafeField.get(null) as sun.misc.Unsafe).allocateInstance(SettingsStore::class.java) as SettingsStore
        SettingsStore::class.java.getDeclaredField("settingsFlow").apply { isAccessible = true }.set(store, MutableStateFlow(settings))
        return store
    }
}

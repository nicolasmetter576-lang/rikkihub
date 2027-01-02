package me.rerere.rikkihub.service

import android.app.Application
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteTransactionListener
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.claudelife.ClaudeLifeManager
import me.rerere.rikkihub.data.ai.GenerationLoop
import me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkihub.data.ai.TranslationHandler
import me.rerere.rikkihub.data.ai.channelFlowDeliveringFailure
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.ai.qubagu.Qubagu
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ChatToolFactory
import me.rerere.rikkihub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkihub.data.ai.tools.local.LocalTools
import me.rerere.rikkihub.data.ai.transformers.AssistantTemplateLoader
import me.rerere.rikkihub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkihub.data.board.WorkAction
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.cli.AgyProviderAttempt
import me.rerere.rikkihub.data.cli.CliContentSafetyException
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.datastore.NetworkSetting
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.SQLiteConfiguration
import me.rerere.rikkihub.data.db.dao.ConversationDAO
import me.rerere.rikkihub.data.db.fts.MessageFtsManager
import me.rerere.rikkihub.data.db.fts.SimpleDictManager
import me.rerere.rikkihub.data.db.fts.createMessageFtsTables
import me.rerere.rikkihub.data.event.AppEventBus
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.data.mutation.ConversationBusyException
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.FilesRepository
import me.rerere.rikkihub.data.repository.FolderRepository
import me.rerere.rikkihub.data.repository.MemoryRepository
import me.rerere.rikkihub.data.repository.NoteRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.tts.provider.TTSManager
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

/**
 * 真实文件型 Room 落盘重开设备验收测试（覆盖 v4 7.3 全矩阵、P1-13 与 P1-14）。
 *
 * 每个用例均在独立临时目录下构建真实物理 SQLite WAL 文件型 [AppDatabase]，经由完整生产
 * `dispatch.verify -> dispatch.prepare -> dispatch.checkSync -> attempt.writing` 写前提交序列、
 * 真实 [ConversationRepository]、[GenerationLoop] 与 [ChatService] 验证检查点持久化、
 * `chat-send` 收据生命周期、冻结物理快照崩溃重开、工具多步审批恢复、WorkRun 隐藏槽位追踪、
 * 提交后抛错回读、磁盘满故障注入与 R2A 核心不变量。
 */
@RunWith(AndroidJUnit4::class)
class AgyAttemptPersistenceInstrumentedTest {

    private val appContext: Application
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    private val koin get() = GlobalContext.get()

    /**
     * 挂在测试侧 SQLite OpenHelper / ConversationDAO 上的确定性提交信号与故障注入钩子：
     * - [commitSeq] 在每次最外层 SQLite 事务成功 [SupportSQLiteDatabase.endTransaction] 后严格单调递增；
     * - [beforeUpdateCas] 在事务内 `updateCas` 前触发，用于注入真实的 [SQLiteFullException] 回滚；
     * - [postCommitThrowPredicate] 在 `updateCas` 成功后登记，待最外层 `delegate.endTransaction()`
     *   完成真实 SQLite 提交后立刻抛错，精准验证 `verifyPostWriteFailure` / `verifyReplyPlanStaged` 回读。
     */
    private class DbFaultHooks {
        data class TxFrame(
            var committed: Boolean = false,
            var postCommitError: Throwable? = null,
        )

        val txStack: ThreadLocal<ArrayDeque<TxFrame>> = ThreadLocal.withInitial { ArrayDeque() }
        val commitSeq = MutableStateFlow(0L)
        val beforeUpdateCas = AtomicReference<((id: String, expectedRevision: Long) -> Unit)?>(null)
        val postCommitThrowPredicate = AtomicReference<((id: String, expectedRevision: Long) -> Throwable?)?>(null)

        fun onOutermostTransactionFinished(frame: TxFrame) {
            if (!frame.committed) return
            commitSeq.update { it + 1L }
            frame.postCommitError?.let { throw it }
        }
    }

    private class InterceptingSupportSQLiteDatabase(
        val delegate: SupportSQLiteDatabase,
        private val hooks: DbFaultHooks,
    ) : SupportSQLiteDatabase by delegate {
        private fun pushTx() {
            hooks.txStack.get()!!.addLast(DbFaultHooks.TxFrame())
        }

        override fun beginTransaction() {
            delegate.beginTransaction()
            pushTx()
        }

        override fun beginTransactionNonExclusive() {
            delegate.beginTransactionNonExclusive()
            pushTx()
        }

        override fun beginTransactionReadOnly() {
            delegate.beginTransactionReadOnly()
            pushTx()
        }

        override fun beginTransactionWithListener(transactionListener: SQLiteTransactionListener) {
            delegate.beginTransactionWithListener(transactionListener)
            pushTx()
        }

        override fun beginTransactionWithListenerNonExclusive(transactionListener: SQLiteTransactionListener) {
            delegate.beginTransactionWithListenerNonExclusive(transactionListener)
            pushTx()
        }

        override fun beginTransactionWithListenerReadOnly(transactionListener: SQLiteTransactionListener) {
            delegate.beginTransactionWithListenerReadOnly(transactionListener)
            pushTx()
        }

        override fun setTransactionSuccessful() {
            val stack = hooks.txStack.get()!!
            if (stack.isNotEmpty()) {
                stack.last().committed = true
            }
            delegate.setTransactionSuccessful()
        }

        override fun endTransaction() {
            val stack = hooks.txStack.get()!!
            val frame = if (stack.isNotEmpty()) stack.removeLast() else DbFaultHooks.TxFrame()
            val isOutermost = stack.isEmpty()
            delegate.endTransaction()
            if (isOutermost) {
                hooks.onOutermostTransactionFinished(frame)
            }
        }
    }

    private class InterceptingSupportSQLiteOpenHelper(
        private val delegate: SupportSQLiteOpenHelper,
        private val hooks: DbFaultHooks,
    ) : SupportSQLiteOpenHelper by delegate {
        @Volatile
        private var cachedWritable: InterceptingSupportSQLiteDatabase? = null

        @Volatile
        private var cachedReadable: InterceptingSupportSQLiteDatabase? = null

        override val writableDatabase: SupportSQLiteDatabase
            get() {
                val raw = delegate.writableDatabase
                val existing = cachedWritable
                if (existing != null && existing.delegate === raw) return existing
                return InterceptingSupportSQLiteDatabase(raw, hooks).also { cachedWritable = it }
            }

        override val readableDatabase: SupportSQLiteDatabase
            get() {
                val raw = delegate.readableDatabase
                val existing = cachedReadable
                if (existing != null && existing.delegate === raw) return existing
                return InterceptingSupportSQLiteDatabase(raw, hooks).also { cachedReadable = it }
            }
    }

    private class InterceptingSupportSQLiteOpenHelperFactory(
        private val delegate: SupportSQLiteOpenHelper.Factory,
        private val hooks: DbFaultHooks,
    ) : SupportSQLiteOpenHelper.Factory {
        override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
            InterceptingSupportSQLiteOpenHelper(delegate.create(configuration), hooks)
    }

    private class InterceptingConversationDAO(
        private val delegate: ConversationDAO,
        private val hooks: DbFaultHooks,
    ) : ConversationDAO by delegate {
        override suspend fun updateCas(
            id: String,
            expectedRevision: Long,
            expectedGeneration: Long,
            assistantId: String,
            title: String,
            nodes: String,
            createAt: Long,
            updateAt: Long,
            chatSuggestions: String,
            isPinned: Boolean,
            customSystemPrompt: String,
            modeInjectionIds: String,
            lorebookIds: String,
            diceIds: String,
            workspaceCwd: String,
            workspaceCwdScoped: Boolean,
            folderId: String,
            tavernMetadata: String,
            characterId: String,
            cliSession: String,
            compression: String,
            collaborationOverride: String?,
            expectedReplyEpoch: Long,
            replyEpoch: Long,
            workspaceSelection: String?,
        ): Int {
            hooks.beforeUpdateCas.get()?.invoke(id, expectedRevision)
            val updated = delegate.updateCas(
                id = id,
                expectedRevision = expectedRevision,
                expectedGeneration = expectedGeneration,
                assistantId = assistantId,
                title = title,
                nodes = nodes,
                createAt = createAt,
                updateAt = updateAt,
                chatSuggestions = chatSuggestions,
                isPinned = isPinned,
                customSystemPrompt = customSystemPrompt,
                modeInjectionIds = modeInjectionIds,
                lorebookIds = lorebookIds,
                diceIds = diceIds,
                workspaceCwd = workspaceCwd,
                workspaceCwdScoped = workspaceCwdScoped,
                folderId = folderId,
                tavernMetadata = tavernMetadata,
                characterId = characterId,
                cliSession = cliSession,
                compression = compression,
                collaborationOverride = collaborationOverride,
                expectedReplyEpoch = expectedReplyEpoch,
                replyEpoch = replyEpoch,
                workspaceSelection = workspaceSelection,
            )
            if (updated > 0) {
                hooks.postCommitThrowPredicate.get()?.invoke(id, expectedRevision)?.let { err ->
                    val stack = hooks.txStack.get()!!
                    if (stack.isNotEmpty()) {
                        stack.first().postCommitError = err
                    }
                }
            }
            return updated
        }
    }

    private data class WriteBeforeSendReceipt(
        val requestId: String,
        val sessionId: String,
        val writingAfterToken: String,
        val runId: String?,
        val operationKey: String?,
    )

    private data class ScriptedAgyStep(
        val run: suspend (
            attempt: AgyProviderAttempt?,
            requestId: String,
            sessionId: String,
            messages: List<UIMessage>,
            send: (StreamChunk) -> Unit,
            offerPendingOnly: (StreamChunk) -> Unit,
            beginWriteBeforeSend: suspend () -> WriteBeforeSendReceipt,
        ) -> Unit,
    )

    private class ScriptedAgyProvider(
        steps: List<ScriptedAgyStep>,
    ) : Provider<ProviderSetting.AntigravityCli> {
        private val queue = ArrayDeque(steps)
        val invocations = AtomicInteger(0)
        private val recordedInputsLock = Any()
        private val recordedInputs = mutableListOf<List<UIMessage>>()
        private val recordedWrites = mutableListOf<WriteBeforeSendReceipt>()

        fun snapshotRecordedInputs(): List<List<UIMessage>> = synchronized(recordedInputsLock) {
            recordedInputs.map { it.toList() }
        }

        fun snapshotRecordedWrites(): List<WriteBeforeSendReceipt> = synchronized(recordedInputsLock) {
            recordedWrites.toList()
        }

        /**
         * 严格复现生产 `AcpSession.kt` + `AcpClient.kt` + `AntigravityCliProvider.kt` 写前提交序列：
         * `dispatch.verify()` -> `dispatch.prepare(reqId, sessionId)` (写入 Room `WRITING` 与 `afterToken`) ->
         * `dispatch.checkSync()` -> `attempt.writing()`（含零字节未写出异常回滚保护）。
         */
        private suspend fun performProductionWriteBeforeSend(
            attempt: AgyProviderAttempt?,
            requestId: String,
            sessionId: String,
        ): WriteBeforeSendReceipt {
            val owner = currentCoroutineContext()
            val dispatch = attempt?.dispatch
            owner.ensureActive()
            withContext(NonCancellable) {
                try {
                    owner.ensureActive()
                    dispatch?.verify()
                    owner.ensureActive()
                    if (dispatch != null && !dispatch.attempted) {
                        dispatch.prepare(requestId, sessionId)
                    }
                    if (!owner.isActive) {
                        throw CancellationException("本轮已取消，未发送。")
                    }
                    attempt?.verifyChoices?.invoke()
                    dispatch?.checkSync()
                    attempt?.writing()
                } catch (error: Throwable) {
                    if (attempt?.attempted != true) {
                        try {
                            dispatch?.revertIfUnwritten()
                        } catch (_: Throwable) {
                            attempt?.writing()
                            dispatch?.markRollbackFailed()
                        }
                    }
                    throw error
                }
            }
            val token = dispatch?.committedAfterToken
                ?.takeIf { it.isNotEmpty() }
                ?: CliPrompts.hash("$requestId/$sessionId")
            val target = dispatch?.target
            val receipt = WriteBeforeSendReceipt(
                requestId = requestId,
                sessionId = sessionId,
                writingAfterToken = token,
                runId = target?.runId?.toString(),
                operationKey = target?.operation?.toString(),
            )
            synchronized(recordedInputsLock) {
                recordedWrites += receipt
            }
            return receipt
        }

        override suspend fun listModels(providerSetting: ProviderSetting.AntigravityCli): List<Model> =
            providerSetting.models

        override suspend fun generateText(
            providerSetting: ProviderSetting.AntigravityCli,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): TextGenerationResult {
            error("Managed AGY path must execute via streamText transport")
        }

        override suspend fun streamText(
            providerSetting: ProviderSetting.AntigravityCli,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<StreamChunk> = channelFlowDeliveringFailure<StreamChunk> {
            invocations.incrementAndGet()
            synchronized(recordedInputsLock) {
                recordedInputs += messages.toList()
            }
            val attempt = currentCoroutineContext()[AgyProviderAttempt]
            val requestId = attempt?.beginRequest() ?: Uuid.random().toHexString()
            val syntheticSessionId = "synth-acp-$requestId"
            val step = synchronized(queue) {
                queue.removeFirstOrNull()
            } ?: throw AssertionError(
                "Unexpected AGY provider invocation #${invocations.get()} with no scripted step remaining"
            )
            step.run(
                attempt,
                requestId,
                syntheticSessionId,
                messages,
                { chunk ->
                    attempt?.pending?.offered(chunk)
                    trySend(chunk)
                },
                { chunk ->
                    attempt?.pending?.offered(chunk)
                },
                {
                    performProductionWriteBeforeSend(attempt, requestId, syntheticSessionId)
                },
            )
        }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)
    }

    private inner class IsolatedAgyFixture(
        val streamOutput: Boolean,
        val localTools: List<LocalToolOption> = emptyList(),
        val collaboration: CollaborationConfig? = null,
    ) {
        val rootDir: File = File(appContext.cacheDir, "agy-attempt-persist-${Uuid.random()}").apply {
            check(mkdirs()) { "Failed to create test root dir: $absolutePath" }
        }
        val dbFile: File = File(rootDir, "room/agy_persistence.db").apply {
            check(parentFile!!.mkdirs()) { "Failed to create Room dir: ${parentFile!!.absolutePath}" }
        }
        private val noBackupDir: File = File(rootDir, "no_backup").apply { check(mkdirs()) }
        private val boardsDir: File = File(rootDir, "boards").apply { check(mkdirs()) }
        private val providerCacheDir: File = File(rootDir, "provider_cache").apply { check(mkdirs()) }
        private val providerIdentityDir: File = File(rootDir, "provider_identity").apply { check(mkdirs()) }
        private val instanceSeq = AtomicInteger(0)
        private val openedInstances = mutableListOf<AppInstance>()
        private val snapshotDbFiles = mutableListOf<File>()

        val model = Model(
            modelId = "agy-persist-test-model",
            displayName = "AGY Persist Test Model",
            abilities = listOf(ModelAbility.TOOL),
            contextLength = 128_000,
        )
        val agyProviderSetting = ProviderSetting.AntigravityCli(
            id = ProviderSetting.AntigravityCli.ID,
            models = listOf(model),
            hostId = "local",
            sourceRevision = "rev-persist-1",
        )
        val assistant = Assistant(
            name = "AGY 持久化测试助手",
            chatModelId = model.id,
            streamOutput = streamOutput,
            enableMemory = false,
            autoConsolidateMemory = false,
            enableWebSearch = false,
            tavernMode = false,
            enableMessageTitle = false,
            workspaceId = null,
            defaultCliAgentId = null,
            contextMessageLimit = 0,
            localTools = localTools,
            collaboration = collaboration,
        )

        inner class AppInstance(
            val provider: ScriptedAgyProvider,
            val targetDbFile: File,
            val hooks: DbFaultHooks = DbFaultHooks(),
        ) {
            private val seq = instanceSeq.incrementAndGet()
            private var closed = false

            val db: AppDatabase = Room.databaseBuilder(
                appContext,
                AppDatabase::class.java,
                targetDbFile.absolutePath,
            )
                .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                .openHelperFactory(
                    InterceptingSupportSQLiteOpenHelperFactory(
                        SQLiteConfiguration.openHelperFactory(appContext),
                        hooks,
                    )
                )
                .addCallback(object : RoomDatabase.Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        val dictPath = SimpleDictManager.dictPath(appContext)
                        db.query("SELECT jieba_dict(?)", arrayOf(dictPath)).use { cursor ->
                            cursor.moveToFirst()
                        }
                        createMessageFtsTables(db)
                    }
                })
                .build()

            val appScope = AppScope()
            val settingsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            private val instanceDir = File(rootDir, "instance-$seq").apply { check(mkdirs()) }
            private val okHttpClient = OkHttpClient()
            private val appEventBus = AppEventBus()
            private val tavernRuntime = TavernRuntime()
            private val dataStore = PreferenceDataStoreFactory.create(
                scope = settingsScope,
                produceFile = { File(instanceDir, "settings.preferences_pb") },
            )
            private val mutationRuntime = MutationRuntime(
                rootDir = File(instanceDir, "mutation"),
                restoreMarkerFile = File(instanceDir, "mutation/restore.marker"),
            )
            val settingsStore: SettingsStore = SettingsStore.forTesting(
                dataStore = dataStore,
                runtime = mutationRuntime,
                scope = settingsScope,
            )
            private val filesManager = FilesManager(
                context = appContext,
                repository = FilesRepository(db.managedFileDao()),
                appScope = appScope,
                retentionDao = db.attachmentRetentionDao(),
            )
            val repo = ConversationRepository(
                conversationDAO = InterceptingConversationDAO(db.conversationDao(), hooks),
                messageNodeDAO = db.messageNodeDao(),
                favoriteDAO = db.favoriteDao(),
                database = db,
                filesManager = filesManager,
                messageFtsManager = MessageFtsManager(db),
                noBackupDir = noBackupDir,
            )
            private val providerManager = ProviderManager(
                client = okHttpClient,
                cacheDir = providerCacheDir,
                identityDir = providerIdentityDir,
            ).apply {
                registerProvider("antigravity_cli", provider)
            }
            private val generationLoop = GenerationLoop(
                context = appContext,
                providerManager = providerManager,
                json = JsonInstant,
            )
            private val memoryRepository = MemoryRepository(db.memoryDao())
            private val skillManager = SkillManager(
                filesRoot = File(instanceDir, "skills").apply { check(mkdirs()) },
                ensureBuiltins = { File(instanceDir, "skills/builtins").apply { check(mkdirs()) } },
                pruneEnabled = {},
            )
            private val chatToolFactory = ChatToolFactory(
                memoryRepository = memoryRepository,
                conversationRepository = repo,
                localTools = LocalTools(appContext, appEventBus, TTSManager(appContext, okHttpClient), settingsStore),
                mcpManager = koin.get<McpManager>(),
                skillManager = skillManager,
                workspaceRepository = koin.get<WorkspaceRepository>(),
                context = appContext,
                settingsStore = settingsStore,
                generationLoop = generationLoop,
                qubagu = Qubagu(tavernRuntime.regexFactory),
                filesManager = filesManager,
            )
            private val pebbleEngine = PebbleEngine.Builder()
                .loader(AssistantTemplateLoader(settingsStore = settingsStore))
                .defaultLocale(Locale.getDefault())
                .autoEscaping(false)
                .build()
            lateinit var chatService: ChatService
                private set

            suspend fun start() {
                settingsStore.update { current ->
                    current.copy(
                        providers = listOf(agyProviderSetting),
                        assistants = listOf(assistant),
                        assistantId = assistant.id,
                        chatModelId = model.id,
                        enableAutoTitle = false,
                        enableSuggestion = false,
                        networkSetting = NetworkSetting(enableAutoRetry = false),
                    )
                }
                withTimeout(10_000) {
                    settingsStore.settingsFlow.first { s ->
                        !s.init &&
                            s.assistantId == assistant.id &&
                            s.chatModelId == model.id &&
                            s.assistants.any { it.id == assistant.id } &&
                            s.providers.any { it is ProviderSetting.AntigravityCli }
                    }
                }
                chatService = ChatService(
                    context = appContext,
                    appScope = appScope,
                    appEventBus = appEventBus,
                    settingsStore = settingsStore,
                    conversationRepo = repo,
                    memoryRepository = memoryRepository,
                    memoryConsolidationScheduler = koin.get<MemoryConsolidationScheduler>(),
                    generationLoop = generationLoop,
                    translationHandler = TranslationHandler(providerManager = providerManager),
                    templateTransformer = TemplateTransformer(engine = pebbleEngine, settingsStore = settingsStore),
                    providerManager = providerManager,
                    chatToolFactory = chatToolFactory,
                    mcpManager = koin.get<McpManager>(),
                    filesManager = filesManager,
                    workspaceRepository = koin.get<WorkspaceRepository>(),
                    folderRepository = FolderRepository(db.folderDao(), db.conversationDao()),
                    claudeLifeManager = koin.get<ClaudeLifeManager>(),
                    tavernRuntime = tavernRuntime,
                    skillManager = skillManager,
                    noteRepository = NoteRepository(db.noteDao(), appScope),
                    boardRepository = BoardRepository(db.boardDao(), boardsDir),
                )
            }

            suspend fun openConversation(conversationId: Uuid) {
                chatService.addConversationReference(conversationId)
                chatService.initializeConversation(conversationId)
            }

            suspend fun awaitDbCommit(
                description: String,
                timeoutMs: Long = 15_000,
                predicate: suspend () -> Boolean,
            ) {
                try {
                    withTimeout(timeoutMs) {
                        hooks.commitSeq.first { predicate() }
                    }
                } catch (timeout: Throwable) {
                    val errs = if (::chatService.isInitialized) {
                        chatService.errors.value.joinToString("; ") { "${it.title}:${it.error}" }
                    } else ""
                    throw AssertionError("Timed out waiting for DB commit [$description] (errors=[$errs])", timeout)
                }
            }

            suspend fun awaitConversationState(
                conversationId: Uuid,
                description: String,
                timeoutMs: Long = 15_000,
                predicate: (Conversation) -> Boolean,
            ): Conversation {
                return try {
                    withTimeout(timeoutMs) {
                        chatService.getConversationFlow(conversationId).first { predicate(it) }
                    }
                } catch (timeout: Throwable) {
                    val errs = chatService.errors.value.joinToString("; ") { "${it.title}:${it.error}" }
                    throw AssertionError("Timed out waiting for state [$description] (errors=[$errs])", timeout)
                }
            }

            /**
             * 通过无副作用的 `restoreConfigurationConversation { it }` 获取并释放同一 `session.withPersistence` 锁，
             * 严格确定性地证明最近一次检查点持久化事务已退出 `persistenceMutex` 临界区（零 `delay` 猜测）。
             */
            suspend fun awaitPersistenceReleased(
                conversationId: Uuid,
                allowReplyPlanBusy: Boolean = false,
            ) {
                withTimeout(10_000) {
                    try {
                        chatService.restoreConfigurationConversation(conversationId) { it }
                    } catch (busy: ConversationBusyException) {
                        if (!allowReplyPlanBusy) throw busy
                    }
                }
            }

            suspend fun closeGracefully() {
                if (closed) return
                closed = true
                if (::chatService.isInitialized) {
                    runCatching { chatService.cleanup() }
                }
                appScope.cancel()
                settingsScope.cancel()
                runCatching { db.close() }
            }

            /**
             * 真实崩溃一致物理快照重开：
             * 1. 在旧生成仍停在显式屏障、且最近一次检查点事务已提交并释放 `persistenceMutex` 的精确瞬间，
             *    直接按字节拷贝实时 SQLite 文件（`<db>` 与 `<-wal>`，不拷贝 `<-shm>` 也不做优雅 checkpoint）至全新的隔离路径，
             *    由 SQLite 打开快照时按真实 `SIGKILL` 路径从 `<-wal>` 重建 WAL 索引；
             * 2. 随后再取消/撕毁旧 [ChatService] 与协程作用域，并用 `withTimeout(10_000)` 断言旧生成 Job 确实终止；
             * 3. 旧协程的 `finally` / `onCompletion` 绝无可能触碰已冻结的崩溃快照文件！
             */
            suspend fun captureFrozenCrashSnapshotAndTearDown(
                conversationId: Uuid,
                unblockProvider: () -> Unit,
            ): File {
                check(!closed) { "Instance already closed before crash snapshot" }
                val snapshotDb = File(rootDir, "crash-reopen-${Uuid.random()}.db")
                snapshotDbFiles += snapshotDb
                withContext(Dispatchers.IO) {
                    check(targetDbFile.exists()) { "Live SQLite DB file missing: ${targetDbFile.absolutePath}" }
                    targetDbFile.copyTo(snapshotDb, overwrite = true)
                    val liveWal = File("${targetDbFile.absolutePath}-wal")
                    if (liveWal.exists()) {
                        liveWal.copyTo(File("${snapshotDb.absolutePath}-wal"), overwrite = true)
                    }
                }

                closed = true
                val activeJob = if (::chatService.isInitialized) {
                    chatService.getGenerationJobStateFlow(conversationId).first()
                } else null
                unblockProvider()
                if (::chatService.isInitialized) {
                    runCatching { chatService.cleanup() }
                }
                appScope.cancel()
                settingsScope.cancel()
                if (activeJob != null) {
                    withTimeout(10_000) {
                        activeJob.join()
                    }
                    assertTrue(
                        "Old generation job must have terminated after crash teardown",
                        activeJob.isCompleted,
                    )
                }
                runCatching { db.close() }
                return snapshotDb
            }
        }

        suspend fun openInstance(
            steps: List<ScriptedAgyStep> = emptyList(),
            targetDbFile: File = dbFile,
            hooks: DbFaultHooks = DbFaultHooks(),
            beforeStart: (suspend (AppInstance) -> Unit)? = null,
        ): AppInstance {
            val instance = AppInstance(ScriptedAgyProvider(steps), targetDbFile, hooks)
            openedInstances += instance
            beforeStart?.invoke(instance)
            instance.start()
            return instance
        }

        suspend fun cleanup() {
            for (instance in openedInstances.asReversed()) {
                runCatching { instance.closeGracefully() }
            }
            openedInstances.clear()
            for (snap in snapshotDbFiles) {
                runCatching { snap.delete() }
                runCatching { File("${snap.absolutePath}-wal").delete() }
                runCatching { File("${snap.absolutePath}-shm").delete() }
            }
            snapshotDbFiles.clear()
            rootDir.deleteRecursively()
        }
    }

    private suspend fun withFixture(
        streamOutput: Boolean,
        localTools: List<LocalToolOption> = emptyList(),
        collaboration: CollaborationConfig? = null,
        block: suspend (IsolatedAgyFixture) -> Unit,
    ) {
        val fixture = IsolatedAgyFixture(
            streamOutput = streamOutput,
            localTools = localTools,
            collaboration = collaboration,
        )
        var failure: Throwable? = null
        try {
            block(fixture)
        } catch (t: Throwable) {
            failure = t
            throw t
        } finally {
            runCatching { fixture.cleanup() }.onFailure { cleanupError ->
                failure?.addSuppressed(cleanupError)
            }
        }
    }

    private suspend fun awaitGenerationIdle(
        chat: ChatService,
        conversationId: Uuid,
        providerEntered: CompletableDeferred<Unit>? = null,
        timeoutMs: Long = 20_000,
    ) {
        withTimeout(timeoutMs) {
            providerEntered?.await()
            chat.getGenerationJobStateFlow(conversationId).first { it == null }
        }
    }

    private suspend fun awaitChatSendKey(
        instance: IsolatedAgyFixture.AppInstance,
        conversationId: Uuid,
        userMessageId: Uuid,
    ): String = instance.repo.chatSends.key(conversationId, userMessageId)

    private inline fun <reified T : Throwable> Throwable.hasCauseOfType(): Boolean {
        val queue = ArrayDeque<Throwable>()
        val seen = HashSet<Throwable>()
        queue.addLast(this)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!seen.add(cur)) continue
            if (cur is T) return true
            cur.cause?.let(queue::addLast)
            cur.suppressed.forEach(queue::addLast)
        }
        return false
    }

    private fun cliInput(
        attempt: String,
        call: String = "initial",
        bytes: Long = 128L,
    ) = UIMessage.CliInput(
        attempt = attempt,
        messageId = null,
        part = 0,
        kind = "text",
        sha256 = "sha-$attempt-$call",
        totalBytes = bytes,
        retainedBytes = bytes,
        call = call,
    )

    private fun cliNotice(
        attempt: String,
        kind: String = "checkpoint",
    ) = UIMessage.CliNotice(
        attempt = attempt,
        prompt = 0,
        kind = kind,
    )

    // =========================================================================
    // 1. P1-13 + 7.3：普通流式与非流式 A→B 内部重试全生命周期收据校验与重开切版
    // =========================================================================

    @Test(timeout = 60_000)
    fun streamingAtoBRetryReceiptLifecycleSurvivesRoomReopenAndBranchSwitching() = runBlocking {
        verifyNormalAtoBRetryReopen(streamOutput = true)
    }

    @Test(timeout = 60_000)
    fun nonStreamingAtoBRetryReceiptLifecycleSurvivesRoomReopenWithoutOverwriteOrDuplicateNode() = runBlocking {
        verifyNormalAtoBRetryReopen(streamOutput = false)
    }

    private suspend fun verifyNormalAtoBRetryReopen(streamOutput: Boolean) = withFixture(streamOutput) { fixture ->
        val modeLabel = if (streamOutput) "streaming" else "non-streaming"
        val conversationId = Uuid.random()
        val turn1Entered = CompletableDeferred<Unit>()
        val allowResetAfterFirstCheckpoint = CompletableDeferred<Unit>()
        val allowBFinishAfterASeal = CompletableDeferred<Unit>()
        val turn1WriteReceipt = AtomicReference<WriteBeforeSendReceipt?>(null)
        val aPrefix = "第一版前缀-$modeLabel"
        val aSuffix = "-Alpha收尾"
        val aText = aPrefix + aSuffix
        val bText = "第二版最终正文-Beta-$modeLabel"

        val instance1 = fixture.openInstance(
            steps = listOf(
                ScriptedAgyStep { attempt, reqId, _, _, send, _, beginWriteBeforeSend ->
                    val writeInfo = beginWriteBeforeSend()
                    turn1WriteReceipt.set(writeInfo)
                    turn1Entered.complete(Unit)
                    attempt?.input = listOf(cliInput(reqId, call = "turn1-$modeLabel"))
                    send(StreamChunk.TextStart("1"))
                    send(StreamChunk.TextDelta("1", aPrefix))
                    if (streamOutput) {
                        // 流式模式在 A 首个检查点处停住，验证 chat-send 收据为 WRITING 且输入行未提前移除
                        allowResetAfterFirstCheckpoint.await()
                    }
                    send(StreamChunk.TextDelta("1", aSuffix))
                    send(StreamChunk.TextEnd("1"))
                    send(StreamChunk.Usage(UsageUpdate(promptTokens = 90)))
                    send(StreamChunk.Reset)
                    send(StreamChunk.TextStart("2"))
                    // 在 A 封版后、B 落盘前停住，验证 chat-send 收据保持 WRITING 且输入行仍在
                    allowBFinishAfterASeal.await()
                    send(StreamChunk.TextDelta("2", bText))
                    send(StreamChunk.TextEnd("2"))
                    send(StreamChunk.Usage(UsageUpdate(completionTokens = 14)))
                    send(StreamChunk.Finish("end_turn", reqId, fixture.model.modelId))
                }
            )
        )
        instance1.repo.insertConversation(
            Conversation(
                id = conversationId,
                assistantId = fixture.assistant.id,
                title = "A-to-B-$modeLabel",
                messageNodes = emptyList(),
            )
        )
        instance1.openConversation(conversationId)

        val sendDeferred = instance1.chatService.sendMessage(
            conversationId = conversationId,
            content = listOf(UIMessagePart.Text("请输出完整回答-$modeLabel")),
        )
        assertNotNull("[$modeLabel] AGY sendMessage must return staging deferred", sendDeferred)
        withTimeout(10_000) { sendDeferred!!.await() }
        withTimeout(10_000) { turn1Entered.await() }

        val writeInfo = checkNotNull(turn1WriteReceipt.get())
        val expectedRunId = checkNotNull(writeInfo.runId) { "[$modeLabel] dispatch target must carry runId" }
        val userMsgId = Uuid.parse(checkNotNull(writeInfo.operationKey))
        val sendKey = awaitChatSendKey(instance1, conversationId, userMsgId)

        if (streamOutput) {
            // Stage 1（流式首个检查点 in-flight）：receipt == WRITING，runId/afterToken 精确匹配，pending 输入行保留
            instance1.awaitDbCommit("[$modeLabel] A first preview checkpoint") {
                val stored = instance1.repo.getConversationById(conversationId, seedBaseline = false)
                stored?.messageNodes?.getOrNull(1)?.currentMessage?.toText() == aPrefix
            }
            instance1.awaitPersistenceReleased(conversationId)
            val atFirstCheckpoint = checkNotNull(instance1.db.operationReceiptDao().get(sendKey)) {
                "[$modeLabel] chat-send receipt must exist at first checkpoint"
            }
            assertEquals("[$modeLabel] receipt must be WRITING at first checkpoint (never HELD)", "WRITING", atFirstCheckpoint.phase)
            assertEquals("[$modeLabel] receipt runId mismatch at first checkpoint", expectedRunId, atFirstCheckpoint.beforeToken)
            assertEquals("[$modeLabel] receipt afterToken mismatch at first checkpoint", writeInfo.writingAfterToken, atFirstCheckpoint.afterToken)
            val pendingAtFirst = instance1.repo.chatSends.pending(conversationId)
            assertEquals("[$modeLabel] pending input row must be retained at first checkpoint", 1, pendingAtFirst.size)
            assertEquals("[$modeLabel] pending input phase must be WRITING", "WRITING", pendingAtFirst.single().phase)
            assertEquals("[$modeLabel] pending input afterToken mismatch", writeInfo.writingAfterToken, pendingAtFirst.single().afterToken)
            allowResetAfterFirstCheckpoint.complete(Unit)
        }

        // Stage 2（Attempt A 封版 Interrupted -> B）：receipt 保持 WRITING，runId/afterToken 匹配，pending 输入行保留
        instance1.awaitDbCommit("[$modeLabel] Attempt A sealed in Room") {
            val stored = instance1.repo.getConversationById(conversationId, seedBaseline = false)
            val msg = stored?.messageNodes?.getOrNull(1)?.messages?.singleOrNull()
            msg != null && msg.toText() == aText && msg.stopReason == MessageStopReason.INCOMPLETE && msg.finishedAt != null
        }
        instance1.awaitPersistenceReleased(conversationId)
        val atASeal = checkNotNull(instance1.db.operationReceiptDao().get(sendKey)) {
            "[$modeLabel] chat-send receipt must exist at A seal"
        }
        assertEquals("[$modeLabel] receipt must stay WRITING at A seal", "WRITING", atASeal.phase)
        assertEquals("[$modeLabel] receipt runId mismatch at A seal", expectedRunId, atASeal.beforeToken)
        assertEquals("[$modeLabel] receipt afterToken mismatch at A seal", writeInfo.writingAfterToken, atASeal.afterToken)
        val pendingAtASeal = instance1.repo.chatSends.pending(conversationId)
        assertEquals("[$modeLabel] pending input row must still be retained at A seal", 1, pendingAtASeal.size)
        assertEquals("[$modeLabel] pending input phase must still be WRITING at A seal", "WRITING", pendingAtASeal.single().phase)

        // 放行 B 完成提交
        allowBFinishAfterASeal.complete(Unit)
        awaitGenerationIdle(instance1.chatService, conversationId)

        val errorsBeforeReopen = instance1.chatService.errors.value.filter { it.conversationId == conversationId }
        assertTrue(
            "[$modeLabel] expected no chat errors after normal A->B retry, got $errorsBeforeReopen",
            errorsBeforeReopen.isEmpty(),
        )
        assertEquals(
            "[$modeLabel] internal A->B retry must run inside a single provider invocation",
            1,
            instance1.provider.invocations.get(),
        )

        // Stage 3（最终成功提交）：receipt 精确推进到 APPLIED，afterToken = hash(writingToken/msgBId)，pending 输入行移除
        val persistedBeforeReopen = checkNotNull(instance1.repo.getConversationById(conversationId, seedBaseline = false))
        val committedBId = persistedBeforeReopen.messageNodes[1].messages[1].id
        val atCommit = checkNotNull(instance1.db.operationReceiptDao().get(sendKey)) {
            "[$modeLabel] chat-send receipt must exist after final commit"
        }
        assertEquals("[$modeLabel] receipt must transition to APPLIED on final commit", "APPLIED", atCommit.phase)
        assertEquals("[$modeLabel] committed receipt runId mismatch", expectedRunId, atCommit.beforeToken)
        assertEquals(
            "[$modeLabel] committed receipt afterToken must bind writingToken + final replyId",
            CliPrompts.hash("${writeInfo.writingAfterToken}/$committedBId"),
            atCommit.afterToken,
        )
        assertTrue(
            "[$modeLabel] pending input row must be removed at final commit",
            instance1.repo.chatSends.pending(conversationId).isEmpty(),
        )
        assertFalse(
            "[$modeLabel] hasAnyInputs must be false after final commit",
            instance1.repo.chatSends.hasAnyInputs(conversationId),
        )

        // 销毁旧 ChatService/会话缓存并关闭物理 Room DB
        instance1.closeGracefully()

        // 从同一物理 dbFile 重新打开全新的 AppDatabase + ConversationRepository + ChatService
        val turn2Entered = CompletableDeferred<Unit>()
        val turn2WriteReceipt = AtomicReference<WriteBeforeSendReceipt?>(null)
        val instance2 = fixture.openInstance(
            steps = listOf(
                ScriptedAgyStep { _, reqId, _, _, send, _, beginWriteBeforeSend ->
                    turn2WriteReceipt.set(beginWriteBeforeSend())
                    turn2Entered.complete(Unit)
                    send(StreamChunk.TextStart("1"))
                    send(StreamChunk.TextDelta("1", "第二轮基于B的续答"))
                    send(StreamChunk.TextEnd("1"))
                    send(StreamChunk.Finish("end_turn", reqId, fixture.model.modelId))
                }
            )
        )
        val persisted = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false)) {
            "[$modeLabel] conversation must exist after Room reopen"
        }
        assertEquals("[$modeLabel] reopened conversation must have [U, N]", 2, persisted.messageNodes.size)
        val assistantNode = persisted.messageNodes[1]
        assertEquals("[$modeLabel] second node must be ASSISTANT", MessageRole.ASSISTANT, assistantNode.role)
        assertEquals("[$modeLabel] assistant node N must contain both A and B", 2, assistantNode.messages.size)
        val msgA = assistantNode.messages[0]
        val msgB = assistantNode.messages[1]
        assertNotEquals("[$modeLabel] A and B must have distinct message IDs", msgA.id, msgB.id)
        assertEquals("[$modeLabel] reopened node must default-select 2/2 (B)", 1, assistantNode.selectIndex)
        assertEquals("[$modeLabel] default selected message must be B", msgB.id, assistantNode.currentMessage.id)
        assertEquals("[$modeLabel] B full text mismatch after reopen", bText, msgB.toText())
        assertNull("[$modeLabel] completed B must have null stopReason", msgB.stopReason)
        assertNull("[$modeLabel] completed B must not be marked stopped", msgB.stopped)
        assertEquals("[$modeLabel] A full text mismatch after reopen", aText, msgA.toText())
        assertEquals("[$modeLabel] interrupted A must retain INCOMPLETE", MessageStopReason.INCOMPLETE, msgA.stopReason)
        assertNull("[$modeLabel] interrupted A must have stopped == null", msgA.stopped)
        assertEquals("[$modeLabel] A must retain turn-1 request receipt", listOf(writeInfo.requestId), msgA.cliInput.map { it.attempt })
        assertEquals("[$modeLabel] B must retain turn-1 request receipt", listOf(writeInfo.requestId), msgB.cliInput.map { it.attempt })
        val reopenedReceipt = checkNotNull(instance2.db.operationReceiptDao().get(sendKey))
        assertEquals("[$modeLabel] reopened chat-send receipt must remain APPLIED", "APPLIED", reopenedReceipt.phase)

        // 验证 2/2 -> 1/2 -> 2/2 切版
        instance2.openConversation(conversationId)
        instance2.chatService.selectMessageNode(
            conversationId = conversationId,
            nodeId = assistantNode.id,
            selectIndex = 0,
            expectedCurrentId = msgB.id,
            expectedTargetId = msgA.id,
        )
        val afterSelectA = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
        assertEquals("[$modeLabel] selectIndex must persist as 0", 0, afterSelectA.messageNodes[1].selectIndex)
        assertEquals("[$modeLabel] selected message must be A", msgA.id, afterSelectA.messageNodes[1].currentMessage.id)
        assertEquals("[$modeLabel] A full text readable on 1/2", aText, afterSelectA.messageNodes[1].currentMessage.toText())

        instance2.chatService.selectMessageNode(
            conversationId = conversationId,
            nodeId = assistantNode.id,
            selectIndex = 1,
            expectedCurrentId = msgA.id,
            expectedTargetId = msgB.id,
        )
        val afterSelectB = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
        assertEquals("[$modeLabel] selectIndex must persist as 1", 1, afterSelectB.messageNodes[1].selectIndex)
        assertEquals("[$modeLabel] selected message must be B", msgB.id, afterSelectB.messageNodes[1].currentMessage.id)

        // 下一轮发送必须仅携带所选分支 B 且拿到新的 APPLIED 收据
        val turn2Deferred = instance2.chatService.sendMessage(
            conversationId = conversationId,
            content = listOf(UIMessagePart.Text("第二轮问题")),
        )
        assertNotNull(turn2Deferred)
        withTimeout(10_000) { turn2Deferred!!.await() }
        awaitGenerationIdle(instance2.chatService, conversationId, providerEntered = turn2Entered)
        val sentToTurn2 = instance2.provider.snapshotRecordedInputs().single()
        val assistantTextsSent = sentToTurn2.filter { it.role == MessageRole.ASSISTANT }.map { it.toText() }
        assertTrue("[$modeLabel] follow-up must include selected B, got $assistantTextsSent", assistantTextsSent.any { it.contains(bText) })
        assertFalse("[$modeLabel] follow-up must never include unselected A, got $assistantTextsSent", assistantTextsSent.any { it.contains(aText) })
        val write2 = checkNotNull(turn2WriteReceipt.get())
        val turn2Key = awaitChatSendKey(instance2, conversationId, Uuid.parse(checkNotNull(write2.operationKey)))
        assertEquals("APPLIED", instance2.db.operationReceiptDao().get(turn2Key)?.phase)
    }

    // =========================================================================
    // 2. P1-14 #1/#2/#3：确认 A 后、B 首次检查点前冻结 SQLite 崩溃快照重开
    // =========================================================================

    @Test(timeout = 60_000)
    fun frozenCrashSnapshotAfterSealedABeforeBCheckpointPreservesIncompleteAOnly() = runBlocking {
        withFixture(streamOutput = true) { fixture ->
            val conversationId = Uuid.random()
            val holdAfterReset = CompletableDeferred<Unit>()
            val writeReceiptRef = AtomicReference<WriteBeforeSendReceipt?>(null)
            val aText = "A段前半部分，A段后半完整收尾"

            val instance1 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { _, _, _, _, send, _, beginWriteBeforeSend ->
                        writeReceiptRef.set(beginWriteBeforeSend())
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "A段前半部分"))
                        send(StreamChunk.TextDelta("1", "，A段后半完整收尾"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        // 仅发非可见的 TextStart("2")，B 尚未到达首个可见检查点，停在屏障等待崩溃快照
                        send(StreamChunk.TextStart("2"))
                        holdAfterReset.await()
                    }
                )
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "CrashSnapshot-After-A",
                    messageNodes = emptyList(),
                )
            )
            instance1.openConversation(conversationId)

            val sendDeferred = instance1.chatService.sendMessage(
                conversationId = conversationId,
                content = listOf(UIMessagePart.Text("写完A后在B检查点前崩溃")),
            )
            assertNotNull(sendDeferred)
            withTimeout(10_000) { sendDeferred!!.await() }

            // 确定性屏障：等待 Interrupted(A->B) 封版事务真实提交且 persistenceMutex 释放（零 delay）
            instance1.awaitDbCommit("Interrupted(A->B) checkpoint committed to Room DB") {
                val stored = instance1.repo.getConversationById(conversationId, seedBaseline = false)
                val msg = stored?.messageNodes?.getOrNull(1)?.messages?.singleOrNull()
                msg != null &&
                    msg.toText() == aText &&
                    msg.stopReason == MessageStopReason.INCOMPLETE &&
                    msg.finishedAt != null
            }
            instance1.awaitPersistenceReleased(conversationId)

            val writeInfo = checkNotNull(writeReceiptRef.get())
            val sendKey = awaitChatSendKey(instance1, conversationId, Uuid.parse(checkNotNull(writeInfo.operationKey)))

            // 在取消/撕毁旧协程之前冻结复制实时 SQLite 文件（<db> + -wal + -shm），确保旧 finally 无法污染快照
            val snapshotDb = instance1.captureFrozenCrashSnapshotAndTearDown(conversationId) {
                holdAfterReset.cancel()
            }

            // 从冻结崩溃快照重开全新 Room + Repo + ChatService（先验裸 WAL 回放态，再启动 ChatService 恢复）
            val preBootChecked = AtomicBoolean(false)
            val followUpEntered = CompletableDeferred<Unit>()
            val followUpWriteRef = AtomicReference<WriteBeforeSendReceipt?>(null)
            val instance2 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { _, reqId, _, _, send, _, beginWriteBeforeSend ->
                        followUpWriteRef.set(beginWriteBeforeSend())
                        followUpEntered.complete(Unit)
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "崩溃恢复后的续问回答"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Finish("end_turn", reqId, fixture.model.modelId))
                    }
                ),
                targetDbFile = snapshotDb,
                beforeStart = { rawInstance ->
                    val rawReceipt = checkNotNull(rawInstance.db.operationReceiptDao().get(sendKey)) {
                        "Frozen crash snapshot must preserve WRITING chat-send receipt untouched by old finally"
                    }
                    assertEquals("Pre-boot crash snapshot receipt must still be WRITING", "WRITING", rawReceipt.phase)
                    assertEquals(writeInfo.runId, rawReceipt.beforeToken)
                    assertEquals(writeInfo.writingAfterToken, rawReceipt.afterToken)
                    assertEquals(1, rawInstance.repo.chatSends.pending(conversationId).size)
                    val rawConv = checkNotNull(rawInstance.repo.getConversationById(conversationId, seedBaseline = false))
                    assertEquals(2, rawConv.messageNodes.size)
                    assertEquals(1, rawConv.messageNodes[1].messages.size)
                    assertEquals(aText, rawConv.messageNodes[1].currentMessage.toText())
                    preBootChecked.set(true)
                },
            )
            assertTrue("Pre-boot WAL verification must have run", preBootChecked.get())

            instance2.openConversation(conversationId)
            val reopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals("Reopened conversation must have [U, N]", 2, reopened.messageNodes.size)
            val node = reopened.messageNodes[1]
            assertEquals("Assistant node must contain only A (no blank B)", 1, node.messages.size)
            assertEquals("Selected version must remain index 0 (A)", 0, node.selectIndex)
            val recoveredA = node.currentMessage
            assertEquals("A full text must be intact after crash snapshot reopen", aText, recoveredA.toText())
            assertEquals("A must stay INCOMPLETE", MessageStopReason.INCOMPLETE, recoveredA.stopReason)
            assertNull("A must not be marked user-stopped", recoveredA.stopped)
            assertNotNull("Sealed A must keep finishedAt", recoveredA.finishedAt)
            assertEquals("Reopening must not auto-resend to provider", 0, instance2.provider.invocations.get())

            // Boot 恢复必须把崩溃前 WRITING 收据结算为 UNCONFIRMED（绝非 CANCELLED/HELD）并放行后续新发送
            val settledReceipt = checkNotNull(instance2.db.operationReceiptDao().get(sendKey))
            assertEquals("Crash-recovered WRITING receipt must settle to UNCONFIRMED", "UNCONFIRMED", settledReceipt.phase)
            assertFalse("Pending inputs must be cleared after crash recovery", instance2.repo.chatSends.hasAnyInputs(conversationId))

            val followUpDeferred = instance2.chatService.sendMessage(
                conversationId = conversationId,
                content = listOf(UIMessagePart.Text("恢复后再发一轮")),
            )
            assertNotNull(followUpDeferred)
            withTimeout(10_000) { followUpDeferred!!.await() }
            awaitGenerationIdle(instance2.chatService, conversationId, providerEntered = followUpEntered)
            val followUpWrite = checkNotNull(followUpWriteRef.get())
            val followUpKey = awaitChatSendKey(instance2, conversationId, Uuid.parse(checkNotNull(followUpWrite.operationKey)))
            assertEquals("APPLIED", instance2.db.operationReceiptDao().get(followUpKey)?.phase)
        }
    }

    // =========================================================================
    // 3. P1-14 #1/#2/#3：B 首次检查点后、请求未结束即冻结崩溃快照重开
    // =========================================================================

    @Test(timeout = 60_000)
    fun frozenCrashSnapshotAfterBFirstCheckpointPreservesIncompleteBPrefixAndSwitchToA() = runBlocking {
        withFixture(streamOutput = true) { fixture ->
            val conversationId = Uuid.random()
            val holdAfterBCheckpoint = CompletableDeferred<Unit>()
            val writeReceiptRef = AtomicReference<WriteBeforeSendReceipt?>(null)
            val aText = "完整旧版A正文"
            val bPrefix = "新版B已落盘前缀"

            val instance1 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { _, _, _, _, send, _, beginWriteBeforeSend ->
                        writeReceiptRef.set(beginWriteBeforeSend())
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", aText))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", bPrefix))
                        // 不发 TextEnd / Finish，停在屏障等待 B 首次可见检查点落盘后冻结快照
                        holdAfterBCheckpoint.await()
                    }
                )
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "CrashSnapshot-After-B-Checkpoint",
                    messageNodes = emptyList(),
                )
            )
            instance1.openConversation(conversationId)

            val sendDeferred = instance1.chatService.sendMessage(
                conversationId = conversationId,
                content = listOf(UIMessagePart.Text("B首个可见检查点后直接崩溃")),
            )
            assertNotNull(sendDeferred)
            withTimeout(10_000) { sendDeferred!!.await() }

            instance1.awaitDbCommit("B first visible checkpoint committed alongside sealed A") {
                val stored = instance1.repo.getConversationById(conversationId, seedBaseline = false)
                val node = stored?.messageNodes?.getOrNull(1)
                node != null &&
                    node.messages.size == 2 &&
                    node.selectIndex == 1 &&
                    node.messages[0].toText() == aText &&
                    node.messages[1].toText() == bPrefix
            }
            instance1.awaitPersistenceReleased(conversationId)

            val writeInfo = checkNotNull(writeReceiptRef.get())
            val sendKey = awaitChatSendKey(instance1, conversationId, Uuid.parse(checkNotNull(writeInfo.operationKey)))

            val snapshotDb = instance1.captureFrozenCrashSnapshotAndTearDown(conversationId) {
                holdAfterBCheckpoint.cancel()
            }

            val instance2 = fixture.openInstance(
                steps = emptyList(),
                targetDbFile = snapshotDb,
                beforeStart = { rawInstance ->
                    val rawReceipt = checkNotNull(rawInstance.db.operationReceiptDao().get(sendKey))
                    assertEquals("Frozen snapshot before boot must preserve WRITING receipt", "WRITING", rawReceipt.phase)
                    assertEquals(writeInfo.writingAfterToken, rawReceipt.afterToken)
                },
            )
            instance2.openConversation(conversationId)
            val reopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals("Reopened conversation must have [U, N]", 2, reopened.messageNodes.size)
            val node = reopened.messageNodes[1]
            assertEquals("Assistant node must contain both A and provisional B", 2, node.messages.size)
            assertEquals("Default selection must point to B (index 1)", 1, node.selectIndex)
            val msgA = node.messages[0]
            val msgB = node.messages[1]
            assertNotEquals("A and B must have distinct message IDs", msgA.id, msgB.id)
            assertEquals("Sealed A full text must remain intact", aText, msgA.toText())
            assertEquals("Sealed A must be INCOMPLETE", MessageStopReason.INCOMPLETE, msgA.stopReason)
            assertEquals("Confirmed B prefix must be readable", bPrefix, msgB.toText())
            assertEquals(
                "Unfinished B checkpoint must be marked INCOMPLETE on disk",
                MessageStopReason.INCOMPLETE,
                msgB.stopReason,
            )
            assertEquals("UNCONFIRMED", instance2.db.operationReceiptDao().get(sendKey)?.phase)

            // 切回 A 并复核持久化
            instance2.chatService.selectMessageNode(
                conversationId = conversationId,
                nodeId = node.id,
                selectIndex = 0,
                expectedCurrentId = msgB.id,
                expectedTargetId = msgA.id,
            )
            val switched = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals("Switching to A after crash reopen must persist selectIndex == 0", 0, switched.messageNodes[1].selectIndex)
            assertEquals("Switched selection must read A full text", aText, switched.messageNodes[1].currentMessage.toText())
            assertEquals("Reopening must not auto-resend to provider", 0, instance2.provider.invocations.get())
        }
    }

    // =========================================================================
    // 4. P1-13 (#4) + P1-14 (#4)：非流式停止排空 B、写后取消收据与完整/不完整 finalUsage 重开
    // =========================================================================

    @Test(timeout = 60_000)
    fun nonStreamingSingleStepStopDrainsBVerifiesUnconfirmedReceiptAndCompleteFinalUsageReopen() = runBlocking {
        withFixture(streamOutput = false) { fixture ->
            val conversationId = Uuid.random()
            val bReadyToStop = CompletableDeferred<Unit>()
            val write1Ref = AtomicReference<WriteBeforeSendReceipt?>(null)
            val aText = "非流式旧版A正文"
            val bInitialText = "非流式新版B可见输出"
            val bDrainedTail = "——取消排空尾段"
            val bFullText = bInitialText + bDrainedTail

            val instance1 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { attempt, reqId, _, _, send, offerPendingOnly, beginWriteBeforeSend ->
                        write1Ref.set(beginWriteBeforeSend())
                        attempt?.input = listOf(cliInput(reqId, call = "req1-nonstream"))
                        attempt?.cliNotices = listOf(cliNotice(reqId, kind = "req1-notice"))
                        try {
                            send(StreamChunk.TextStart("1"))
                            send(StreamChunk.TextDelta("1", aText))
                            send(StreamChunk.TextEnd("1"))
                            send(StreamChunk.Reset)
                            send(StreamChunk.TextStart("2"))
                            send(StreamChunk.TextDelta("2", bInitialText))
                            send(StreamChunk.Usage(UsageUpdate(promptTokens = 60, completionTokens = 5)))
                            bReadyToStop.complete(Unit)
                            awaitCancellation()
                        } finally {
                            // 模拟真实 AGY 生产者在取消收口时将挂起尾帧写入 Pending 并冻结完整 finalUsage
                            offerPendingOnly(StreamChunk.TextDelta("2", bDrainedTail))
                            attempt?.finalUsage = TokenUsage(promptTokens = 60, completionTokens = 12, totalTokens = 72)
                            attempt?.finalUsageComplete = true
                        }
                    }
                )
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "NonStream-Stop-CompleteUsage",
                    messageNodes = emptyList(),
                )
            )
            instance1.openConversation(conversationId)

            val sendDeferred = instance1.chatService.sendMessage(
                conversationId = conversationId,
                content = listOf(UIMessagePart.Text("非流式停止并排空B")),
            )
            assertNotNull(sendDeferred)
            withTimeout(10_000) { sendDeferred!!.await() }

            // 确定性屏障：A 在 Room 封版 + persistenceMutex 释放 + B 已入队 Pending
            instance1.awaitDbCommit("Non-streaming A sealed in Room before stopping B") {
                val stored = instance1.repo.getConversationById(conversationId, seedBaseline = false)
                val msg = stored?.messageNodes?.getOrNull(1)?.messages?.singleOrNull()
                msg != null && msg.toText() == aText && msg.finishedAt != null
            }
            instance1.awaitPersistenceReleased(conversationId)
            withTimeout(10_000) { bReadyToStop.await() }

            val write1 = checkNotNull(write1Ref.get())
            val sendKey1 = awaitChatSendKey(instance1, conversationId, Uuid.parse(checkNotNull(write1.operationKey)))
            val preStopReceipt = checkNotNull(instance1.db.operationReceiptDao().get(sendKey1))
            assertEquals("Receipt must be WRITING before user stop", "WRITING", preStopReceipt.phase)
            assertEquals(write1.writingAfterToken, preStopReceipt.afterToken)
            assertEquals(1, instance1.repo.chatSends.pending(conversationId).size)

            // 触发用户停止
            instance1.chatService.markGenerationStopped(conversationId)
            instance1.chatService.stopGeneration(conversationId)
            awaitGenerationIdle(instance1.chatService, conversationId)

            val stopErrors = instance1.chatService.errors.value.filter { it.conversationId == conversationId }
            assertTrue("Stopping non-streaming A->B must produce zero errors, got $stopErrors", stopErrors.isEmpty())

            // P1-13 Stage 4：写后取消收据必须进入 UNCONFIRMED（绝非 HELD 或 CANCELLED），pending 输入行移除
            val postStopReceipt = checkNotNull(instance1.db.operationReceiptDao().get(sendKey1))
            assertEquals("Post-write cancel receipt must be UNCONFIRMED", "UNCONFIRMED", postStopReceipt.phase)
            assertEquals(write1.runId, postStopReceipt.beforeToken)
            assertEquals(write1.writingAfterToken, postStopReceipt.afterToken)
            assertFalse("Pending input row must be removed after post-write stop", instance1.repo.chatSends.hasAnyInputs(conversationId))
            assertTrue("hasUnconfirmed must be true after post-write stop", instance1.repo.chatSends.hasUnconfirmed(conversationId))

            instance1.closeGracefully()

            // 重开物理 DB 校验 A、B、完整 finalUsage/lastUsage、UNCONFIRMED 收据及后续续发隔离
            val write2Ref = AtomicReference<WriteBeforeSendReceipt?>(null)
            val turn2Entered = CompletableDeferred<Unit>()
            val instance2 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { attempt, reqId, _, _, send, _, beginWriteBeforeSend ->
                        write2Ref.set(beginWriteBeforeSend())
                        turn2Entered.complete(Unit)
                        attempt?.input = listOf(cliInput(reqId, call = "req2-normal"))
                        attempt?.cliNotices = listOf(cliNotice(reqId, kind = "req2-notice"))
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "第二轮独立请求回答"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Finish("end_turn", reqId, fixture.model.modelId))
                    }
                )
            )
            instance2.openConversation(conversationId)
            val reopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals(2, reopened.messageNodes.size)
            val node = reopened.messageNodes[1]
            assertEquals(2, node.messages.size)
            assertEquals(1, node.selectIndex)
            val msgA = node.messages[0]
            val msgB = node.messages[1]
            assertNotEquals(msgA.id, msgB.id)
            assertEquals(aText, msgA.toText())
            assertNull("A must be unfrozen once B took over", msgA.stopped)
            assertEquals(MessageStopReason.INCOMPLETE, msgA.stopReason)
            assertEquals("B must contain both ingested output and Pending-drained tail", bFullText, msgB.toText())
            assertNotNull("Final stopped B must be persisted with stopped != null", msgB.stopped)

            // P1-14 #4：精确校验完整 finalUsage 与 lastUsage 跨重开保留
            assertEquals("Stopped B usage must survive reopen", TokenUsage(promptTokens = 60, completionTokens = 12, totalTokens = 72), msgB.usage)
            assertEquals("Complete finalUsage must rebuild lastUsage and survive reopen", TokenUsage(promptTokens = 60, completionTokens = 12, totalTokens = 72), msgB.lastUsage)
            assertEquals("Stopped B usageComplete must be false", false, msgB.usageComplete)

            assertEquals(listOf(write1.requestId), msgA.cliInput.map { it.attempt })
            assertEquals(listOf(write1.requestId), msgA.cliNotices.map { it.attempt })
            assertEquals(listOf(write1.requestId), msgB.cliInput.map { it.attempt })
            assertEquals(listOf(write1.requestId), msgB.cliNotices.map { it.attempt })
            assertEquals("Reopened post-write cancel receipt must stay UNCONFIRMED", "UNCONFIRMED", instance2.db.operationReceiptDao().get(sendKey1)?.phase)

            // 切版读取 A 再切回 B
            instance2.chatService.selectMessageNode(conversationId, node.id, 0, msgB.id, msgA.id)
            assertEquals(aText, instance2.chatService.getConversationFlow(conversationId).value.currentMessages[1].toText())
            instance2.chatService.selectMessageNode(conversationId, node.id, 1, msgA.id, msgB.id)
            assertNotNull(instance2.chatService.getConversationFlow(conversationId).value.currentMessages[1].stopped)

            // 重开后发送第二轮独立请求必须无阻断通过且拿到全新 APPLIED 收据与独立 cliInput/cliNotices
            val turn2Deferred = instance2.chatService.sendMessage(
                conversationId = conversationId,
                content = listOf(UIMessagePart.Text("第二轮验证写后取消重开可继续发送")),
            )
            assertNotNull(turn2Deferred)
            withTimeout(10_000) { turn2Deferred!!.await() }
            awaitGenerationIdle(instance2.chatService, conversationId, providerEntered = turn2Entered)
            instance2.closeGracefully()

            val instance3 = fixture.openInstance(steps = emptyList())
            val afterTurn2 = checkNotNull(instance3.repo.getConversationById(conversationId, seedBaseline = false))
            val write2 = checkNotNull(write2Ref.get())
            assertNotEquals(write1.requestId, write2.requestId)
            val sendKey2 = awaitChatSendKey(instance3, conversationId, Uuid.parse(checkNotNull(write2.operationKey)))
            assertEquals("Turn 2 send receipt must transition cleanly to APPLIED", "APPLIED", instance3.db.operationReceiptDao().get(sendKey2)?.phase)
            val turn1Node = afterTurn2.messageNodes[1]
            val turn2Node = afterTurn2.messageNodes[3]
            assertEquals(listOf(write1.requestId), turn1Node.messages[0].cliInput.map { it.attempt })
            assertEquals(listOf(write1.requestId), turn1Node.messages[1].cliInput.map { it.attempt })
            assertEquals(listOf(write2.requestId), turn2Node.currentMessage.cliInput.map { it.attempt })
            assertEquals(listOf(write2.requestId), turn2Node.currentMessage.cliNotices.map { it.attempt })
        }
    }

    @Test(timeout = 60_000)
    fun nonStreamingStopWithIncompleteFinalUsageClearsLastUsageAfterRoomReopen() = runBlocking {
        withFixture(streamOutput = false) { fixture ->
            val conversationId = Uuid.random()
            val bReadyToStop = CompletableDeferred<Unit>()
            val writeRef = AtomicReference<WriteBeforeSendReceipt?>(null)
            val aText = "不完整用量测试-A"
            val bText = "不完整用量测试-B"

            val instance1 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { attempt, _, _, _, send, _, beginWriteBeforeSend ->
                        writeRef.set(beginWriteBeforeSend())
                        try {
                            send(StreamChunk.TextStart("1"))
                            send(StreamChunk.TextDelta("1", aText))
                            send(StreamChunk.TextEnd("1"))
                            send(StreamChunk.Reset)
                            send(StreamChunk.TextStart("2"))
                            send(StreamChunk.TextDelta("2", bText))
                            send(StreamChunk.Usage(UsageUpdate(promptTokens = 80, completionTokens = 4)))
                            bReadyToStop.complete(Unit)
                            awaitCancellation()
                        } finally {
                            attempt?.finalUsage = TokenUsage(promptTokens = 80, completionTokens = 11, totalTokens = 91)
                            attempt?.finalUsageComplete = false
                        }
                    }
                )
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "NonStream-Stop-IncompleteUsage",
                    messageNodes = emptyList(),
                )
            )
            instance1.openConversation(conversationId)

            val sendDeferred = instance1.chatService.sendMessage(
                conversationId = conversationId,
                content = listOf(UIMessagePart.Text("验证不完整finalUsage重开")),
            )
            assertNotNull(sendDeferred)
            withTimeout(10_000) { sendDeferred!!.await() }

            instance1.awaitDbCommit("A sealed before stop") {
                val msg = instance1.repo.getConversationById(conversationId, seedBaseline = false)
                    ?.messageNodes?.getOrNull(1)?.messages?.singleOrNull()
                msg != null && msg.toText() == aText && msg.finishedAt != null
            }
            instance1.awaitPersistenceReleased(conversationId)
            withTimeout(10_000) { bReadyToStop.await() }

            instance1.chatService.markGenerationStopped(conversationId)
            instance1.chatService.stopGeneration(conversationId)
            awaitGenerationIdle(instance1.chatService, conversationId)
            instance1.closeGracefully()

            val writeInfo = checkNotNull(writeRef.get())
            val instance2 = fixture.openInstance(steps = emptyList())
            val sendKey = awaitChatSendKey(instance2, conversationId, Uuid.parse(checkNotNull(writeInfo.operationKey)))
            assertEquals("UNCONFIRMED", instance2.db.operationReceiptDao().get(sendKey)?.phase)
            val reopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            val msgB = reopened.messageNodes[1].messages[1]
            assertEquals(bText, msgB.toText())
            assertNotNull(msgB.stopped)
            assertEquals(TokenUsage(promptTokens = 80, completionTokens = 11, totalTokens = 91), msgB.usage)
            assertNull("Incomplete finalUsage must clear stale lastUsage on disk", msgB.lastUsage)
            assertEquals(false, msgB.usageComplete)
        }
    }

    // =========================================================================
    // 5. 历史重答 U -> N[X] -> H：暂存取消、成功对照、与暂存态崩溃快照重开
    // =========================================================================

    @Test(timeout = 60_000)
    fun historicalRegenerateXtoAtoBCancelledKeepsXAndTailHWithFrozenB() = runBlocking {
        withFixture(streamOutput = true) { fixture ->
            val conversationId = Uuid.random()
            val nodeU1 = UIMessage.user("历史第一问").toMessageNode()
            val nodeN = UIMessage.assistant("旧回答X").toMessageNode()
            val msgX = nodeN.currentMessage
            val nodeU2 = UIMessage.user("旧尾第二问").toMessageNode()
            val nodeH = UIMessage.assistant("旧尾回答H").toMessageNode()

            val bStagedGate = CompletableDeferred<Unit>()
            val aText = "历史重答版本A"
            val bPrefix = "历史重答版本B前缀"
            val bTail = "——取消前排空尾"
            val bFull = bPrefix + bTail

            val instance1 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { _, _, _, _, send, offerPendingOnly, beginWriteBeforeSend ->
                        beginWriteBeforeSend()
                        try {
                            send(StreamChunk.TextStart("1"))
                            send(StreamChunk.TextDelta("1", aText))
                            send(StreamChunk.TextEnd("1"))
                            send(StreamChunk.Reset)
                            send(StreamChunk.TextStart("2"))
                            send(StreamChunk.TextDelta("2", bPrefix))
                            bStagedGate.complete(Unit)
                            awaitCancellation()
                        } finally {
                            offerPendingOnly(StreamChunk.TextDelta("2", bTail))
                        }
                    }
                )
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "Historical-Regen-Cancel",
                    messageNodes = listOf(nodeU1, nodeN, nodeU2, nodeH),
                )
            )
            instance1.openConversation(conversationId)

            val regenOp = Uuid.random()
            instance1.chatService.regenerateAtMessage(
                conversationId = conversationId,
                message = msgX,
                operationId = regenOp,
            )

            withTimeout(10_000) { bStagedGate.await() }
            instance1.awaitDbCommit("Historical regenerate staged A and B in Room") {
                val stored = instance1.repo.getConversationById(conversationId, seedBaseline = false)
                val anchor = stored?.messageNodes?.firstOrNull { it.id == nodeN.id }
                anchor != null && anchor.messages.size == 3 &&
                    anchor.messages.any { it.toText() == aText } &&
                    anchor.messages.any { it.toText() == bPrefix }
            }
            instance1.awaitPersistenceReleased(conversationId, allowReplyPlanBusy = true)

            val stagedInDb = checkNotNull(instance1.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals(4, stagedInDb.messageNodes.size)
            assertEquals(msgX.id, stagedInDb.messageNodes[1].currentMessage.id)
            assertEquals(nodeU2.id, stagedInDb.messageNodes[2].id)
            assertEquals(nodeH.id, stagedInDb.messageNodes[3].id)

            instance1.chatService.stopGeneration(conversationId)
            awaitGenerationIdle(instance1.chatService, conversationId)
            val errors = instance1.chatService.errors.value.filter { it.conversationId == conversationId }
            assertTrue("Cancelling staged historical X->A->B must emit zero errors, got $errors", errors.isEmpty())
            val receipt = instance1.repo.operationReceipt("reply:$conversationId:$regenOp")
            assertEquals("CANCELLED", receipt?.phase)

            instance1.closeGracefully()

            val instance2 = fixture.openInstance(steps = emptyList())
            val reopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals(4, reopened.messageNodes.size)
            val anchor = reopened.messageNodes[1]
            assertEquals(nodeN.id, anchor.id)
            assertEquals(msgX.id, anchor.currentMessage.id)
            assertEquals("旧尾第二问", reopened.messageNodes[2].currentMessage.toText())
            assertEquals("旧尾回答H", reopened.messageNodes[3].currentMessage.toText())
            assertEquals(3, anchor.messages.size)
            assertEquals(3, anchor.messages.map { it.id }.toSet().size)

            val msgA = checkNotNull(anchor.messages.firstOrNull { it.toText() == aText })
            val msgB = checkNotNull(anchor.messages.firstOrNull { it.toText() == bFull })
            assertEquals(MessageStopReason.INCOMPLETE, msgA.stopReason)
            assertNull(msgA.stopped)
            assertNotNull(msgB.stopped)

            instance2.openConversation(conversationId)
            val indexA = anchor.messages.indexOfFirst { it.id == msgA.id }
            val indexB = anchor.messages.indexOfFirst { it.id == msgB.id }
            instance2.chatService.selectMessageNode(conversationId, anchor.id, indexA, msgX.id, msgA.id)
            val onA = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals(msgA.id, onA.messageNodes[1].currentMessage.id)
            assertEquals(aText, onA.messageNodes[1].currentMessage.toText())

            instance2.chatService.selectMessageNode(conversationId, anchor.id, indexB, msgA.id, msgB.id)
            val onB = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals(msgB.id, onB.messageNodes[1].currentMessage.id)
            assertNotNull(onB.messageNodes[1].currentMessage.stopped)

            instance2.chatService.selectMessageNode(conversationId, anchor.id, 0, msgB.id, msgX.id)
            val backToX = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals(4, backToX.messageNodes.size)
            assertEquals(msgX.id, backToX.messageNodes[1].currentMessage.id)
            assertEquals(nodeH.id, backToX.messageNodes[3].id)
        }
    }

    @Test(timeout = 60_000)
    fun historicalRegenerateXtoAtoBCommittedSelectsBAndSwitchToXRestoresTailH() = runBlocking {
        withFixture(streamOutput = true) { fixture ->
            val conversationId = Uuid.random()
            val nodeU1 = UIMessage.user("历史第一问-成功对照").toMessageNode()
            val nodeN = UIMessage.assistant("旧回答X-成功对照").toMessageNode()
            val msgX = nodeN.currentMessage
            val nodeU2 = UIMessage.user("旧尾问题-成功对照").toMessageNode()
            val nodeH = UIMessage.assistant("旧尾回答H-成功对照").toMessageNode()

            val providerEntered = CompletableDeferred<Unit>()
            val aText = "历史成功对照-A"
            val bText = "历史成功对照-B"

            val instance1 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { _, reqId, _, _, send, _, beginWriteBeforeSend ->
                        beginWriteBeforeSend()
                        providerEntered.complete(Unit)
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", aText))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", bText))
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Finish("end_turn", reqId, fixture.model.modelId))
                    }
                )
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "Historical-Regen-Commit",
                    messageNodes = listOf(nodeU1, nodeN, nodeU2, nodeH),
                )
            )
            instance1.openConversation(conversationId)

            val regenOp = Uuid.random()
            instance1.chatService.regenerateAtMessage(
                conversationId = conversationId,
                message = msgX,
                operationId = regenOp,
            )
            awaitGenerationIdle(instance1.chatService, conversationId, providerEntered = providerEntered)

            val errors = instance1.chatService.errors.value.filter { it.conversationId == conversationId }
            assertTrue("Successful historical X->A->B commit must produce zero errors, got $errors", errors.isEmpty())
            assertEquals("APPLIED", instance1.repo.operationReceipt("reply:$conversationId:$regenOp")?.phase)

            instance1.closeGracefully()

            val instance2 = fixture.openInstance(steps = emptyList())
            val reopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals(2, reopened.messageNodes.size)
            val anchor = reopened.messageNodes[1]
            assertEquals(3, anchor.messages.size)
            val msgA = checkNotNull(anchor.messages.firstOrNull { it.toText() == aText })
            val msgB = checkNotNull(anchor.messages.firstOrNull { it.toText() == bText })
            assertEquals(msgB.id, anchor.currentMessage.id)
            assertNull(msgB.stopReason)
            assertEquals(MessageStopReason.INCOMPLETE, msgA.stopReason)

            instance2.openConversation(conversationId)
            instance2.chatService.selectMessageNode(conversationId, anchor.id, 0, msgB.id, msgX.id)
            val restoredX = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals(4, restoredX.messageNodes.size)
            assertEquals(msgX.id, restoredX.messageNodes[1].currentMessage.id)
            assertEquals(nodeU2.id, restoredX.messageNodes[2].id)
            assertEquals(nodeH.id, restoredX.messageNodes[3].id)
            assertEquals("旧尾回答H-成功对照", restoredX.messageNodes[3].currentMessage.toText())
        }
    }

    @Test(timeout = 60_000)
    fun historicalRegenerateStagedCrashSnapshotReopenPreservesXTailHAndStagedVersions() = runBlocking {
        withFixture(streamOutput = true) { fixture ->
            val conversationId = Uuid.random()
            val nodeU1 = UIMessage.user("历史崩溃第一问").toMessageNode()
            val nodeN = UIMessage.assistant("历史崩溃原选X").toMessageNode()
            val msgX = nodeN.currentMessage
            val nodeU2 = UIMessage.user("历史崩溃旧尾问").toMessageNode()
            val nodeH = UIMessage.assistant("历史崩溃旧尾答H").toMessageNode()

            val holdAfterBStaged = CompletableDeferred<Unit>()
            val aText = "历史崩溃已暂存A"
            val bPrefix = "历史崩溃已暂存B前缀"

            val instance1 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { _, _, _, _, send, _, beginWriteBeforeSend ->
                        beginWriteBeforeSend()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", aText))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", bPrefix))
                        holdAfterBStaged.await()
                    }
                )
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "Historical-Crash-Snapshot",
                    messageNodes = listOf(nodeU1, nodeN, nodeU2, nodeH),
                )
            )
            instance1.openConversation(conversationId)

            val regenOp = Uuid.random()
            instance1.chatService.regenerateAtMessage(
                conversationId = conversationId,
                message = msgX,
                operationId = regenOp,
            )

            instance1.awaitDbCommit("Historical staged [X, A, B] committed in Room") {
                val stored = instance1.repo.getConversationById(conversationId, seedBaseline = false)
                val anchor = stored?.messageNodes?.firstOrNull { it.id == nodeN.id }
                anchor != null && anchor.messages.size == 3 &&
                    anchor.messages.any { it.toText() == aText } &&
                    anchor.messages.any { it.toText() == bPrefix }
            }
            instance1.awaitPersistenceReleased(conversationId, allowReplyPlanBusy = true)

            val snapshotDb = instance1.captureFrozenCrashSnapshotAndTearDown(conversationId) {
                holdAfterBStaged.cancel()
            }

            val instance2 = fixture.openInstance(
                steps = emptyList(),
                targetDbFile = snapshotDb,
                beforeStart = { rawInstance ->
                    val rawReceipt = rawInstance.repo.operationReceipt("reply:$conversationId:$regenOp")
                    assertEquals("Frozen historical crash snapshot must stay DISPATCHING", "DISPATCHING", rawReceipt?.phase)
                },
            )
            instance2.openConversation(conversationId)
            val reopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals("Crash reopen must retain all 4 nodes [U1, N, U2, H]", 4, reopened.messageNodes.size)
            val anchor = reopened.messageNodes[1]
            assertEquals("Crash reopen must keep original X selected", msgX.id, anchor.currentMessage.id)
            assertEquals("Crash reopen must preserve tail H", nodeH.id, reopened.messageNodes[3].id)
            assertEquals("Anchor must keep staged [X, A, B]", 3, anchor.messages.size)
            val msgA = checkNotNull(anchor.messages.firstOrNull { it.toText() == aText })
            val msgB = checkNotNull(anchor.messages.firstOrNull { it.toText() == bPrefix })
            assertEquals(MessageStopReason.INCOMPLETE, msgA.stopReason)
            assertEquals(MessageStopReason.INCOMPLETE, msgB.stopReason)
            assertNull("Pure-text historical staged crash must not fabricate pending approval", instance2.repo.interruptedReplyPlan(reopened))

            // 切到 B 再切回 X 恢复旧尾 H
            val indexB = anchor.messages.indexOfFirst { it.id == msgB.id }
            instance2.chatService.selectMessageNode(conversationId, anchor.id, indexB, msgX.id, msgB.id)
            instance2.chatService.selectMessageNode(conversationId, anchor.id, 0, msgB.id, msgX.id)
            val restoredX = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals(4, restoredX.messageNodes.size)
            assertEquals(nodeH.id, restoredX.messageNodes[3].id)
        }
    }

    // =========================================================================
    // 6. 检查点持久化 CAS 冲突阻断（普通尾部 & 历史重答）
    // =========================================================================

    @Test(timeout = 60_000)
    fun sealACheckpointCasConflictBlocksAdvancingToBPreservesPriorStateAndReportsError() = runBlocking {
        withFixture(streamOutput = true) { fixture ->
            val conversationId = Uuid.random()
            val priorUser = UIMessage.user("既有历史问题").toMessageNode()
            val priorAssistant = UIMessage.assistant("既有历史回答").toMessageNode()
            val allowReset = CompletableDeferred<Unit>()
            val providerEntered = CompletableDeferred<Unit>()
            val writeRef = AtomicReference<WriteBeforeSendReceipt?>(null)
            val aInitial = "A首帧已确认草稿"
            val forbiddenB = "绝不该推进的B正文"

            val instance1 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { _, reqId, _, _, send, _, beginWriteBeforeSend ->
                        writeRef.set(beginWriteBeforeSend())
                        providerEntered.complete(Unit)
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", aInitial))
                        allowReset.await()
                        send(StreamChunk.TextDelta("1", "——冲突封版补充"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", forbiddenB))
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Finish("end_turn", reqId, fixture.model.modelId))
                    }
                )
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "CAS-Conflict-Tail",
                    messageNodes = listOf(priorUser, priorAssistant),
                )
            )
            instance1.openConversation(conversationId)

            val sendDeferred = instance1.chatService.sendMessage(
                conversationId = conversationId,
                content = listOf(UIMessagePart.Text("触发CAS冲突的问题")),
            )
            assertNotNull(sendDeferred)
            withTimeout(10_000) { sendDeferred!!.await() }

            instance1.awaitDbCommit("A initial preview checkpoint persisted to Room") {
                val stored = instance1.repo.getConversationById(conversationId, seedBaseline = false)
                stored?.messageNodes?.lastOrNull()?.currentMessage?.toText() == aInitial
            }
            instance1.awaitPersistenceReleased(conversationId)

            // 制造真实 Room 结构性 CAS 冲突
            val externalNode = UIMessage.user("并发外部写入节点").toMessageNode()
            val durableBeforeConflict = checkNotNull(instance1.repo.getConversationById(conversationId, seedBaseline = false))
            instance1.repo.updateConversation(
                durableBeforeConflict.copy(messageNodes = durableBeforeConflict.messageNodes + externalNode)
            )

            allowReset.complete(Unit)
            awaitGenerationIdle(instance1.chatService, conversationId, providerEntered = providerEntered)

            val reportedErrors = instance1.chatService.errors.value.filter { it.conversationId == conversationId }
            assertTrue("CAS conflict must report error, got $reportedErrors", reportedErrors.isNotEmpty())
            assertTrue(
                "Reported error must include MutationConflictException, got ${reportedErrors.map { it.error }}",
                reportedErrors.any { it.error.hasCauseOfType<MutationConflictException>() },
            )
            assertEquals("CAS failure must not retry provider", 1, instance1.provider.invocations.get())

            val writeInfo = checkNotNull(writeRef.get())
            val sendKey = awaitChatSendKey(instance1, conversationId, Uuid.parse(checkNotNull(writeInfo.operationKey)))
            assertNotEquals("CAS-aborted send must NEVER be marked APPLIED", "APPLIED", instance1.db.operationReceiptDao().get(sendKey)?.phase)

            instance1.closeGracefully()

            val instance2 = fixture.openInstance(steps = emptyList())
            val reopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            val allPersistedTexts = reopened.messageNodes.flatMap { node -> node.messages.map { it.toText() } }
            assertFalse("Blocked CAS must never persist B, found in $allPersistedTexts", allPersistedTexts.any { it.contains(forbiddenB) })
            assertTrue(allPersistedTexts.contains("既有历史问题") && allPersistedTexts.contains("既有历史回答"))
            assertTrue(allPersistedTexts.contains(aInitial))
            assertTrue(reopened.messageNodes.any { it.id == externalNode.id && it.currentMessage.toText() == "并发外部写入节点" })
        }
    }

    @Test(timeout = 60_000)
    fun historicalRegenerateSealACasConflictBlocksBReportsErrorAndNeverMarksApplied() = runBlocking {
        withFixture(streamOutput = false) { fixture ->
            val conversationId = Uuid.random()
            val nodeU1 = UIMessage.user("历史冲突第一问").toMessageNode()
            val nodeN = UIMessage.assistant("原选回答X").toMessageNode()
            val msgX = nodeN.currentMessage
            val nodeU2 = UIMessage.user("历史冲突旧尾问").toMessageNode()
            val nodeH = UIMessage.assistant("历史冲突旧尾答H").toMessageNode()

            val readyForConflict = CompletableDeferred<Unit>()
            val allowReset = CompletableDeferred<Unit>()
            val providerEntered = CompletableDeferred<Unit>()
            val forbiddenB = "历史重答绝不该落盘的B"

            val instance1 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { _, reqId, _, _, send, _, beginWriteBeforeSend ->
                        beginWriteBeforeSend()
                        providerEntered.complete(Unit)
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "历史冲突版A"))
                        send(StreamChunk.TextEnd("1"))
                        readyForConflict.complete(Unit)
                        allowReset.await()
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", forbiddenB))
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Finish("end_turn", reqId, fixture.model.modelId))
                    }
                )
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "Historical-CAS-Conflict",
                    messageNodes = listOf(nodeU1, nodeN, nodeU2, nodeH),
                )
            )
            instance1.openConversation(conversationId)

            val regenOp = Uuid.random()
            instance1.chatService.regenerateAtMessage(
                conversationId = conversationId,
                message = msgX,
                operationId = regenOp,
            )

            withTimeout(10_000) { readyForConflict.await() }

            val externalNode = UIMessage.user("外部并发追加破坏stamp").toMessageNode()
            val durable = checkNotNull(instance1.repo.getConversationById(conversationId, seedBaseline = false))
            instance1.repo.updateConversation(
                durable.copy(messageNodes = durable.messageNodes + externalNode)
            )

            allowReset.complete(Unit)
            awaitGenerationIdle(instance1.chatService, conversationId, providerEntered = providerEntered)

            val reportedErrors = instance1.chatService.errors.value.filter { it.conversationId == conversationId }
            assertTrue("Historical CAS conflict must report error, got $reportedErrors", reportedErrors.isNotEmpty())
            assertTrue(
                "Historical CAS conflict must surface MutationConflictException",
                reportedErrors.any { it.error.hasCauseOfType<MutationConflictException>() },
            )
            assertEquals(1, instance1.provider.invocations.get())
            instance1.closeGracefully()

            val instance2 = fixture.openInstance(steps = emptyList())
            val receipt = instance2.repo.operationReceipt("reply:$conversationId:$regenOp")
            assertNotNull(receipt)
            assertNotEquals("APPLIED", receipt?.phase)
            val reopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals(msgX.id, reopened.messageNodes[1].currentMessage.id)
            assertEquals(nodeU2.id, reopened.messageNodes[2].id)
            assertEquals(nodeH.id, reopened.messageNodes[3].id)
            assertTrue(reopened.messageNodes.any { it.id == externalNode.id })
            val allTexts = reopened.messageNodes.flatMap { node -> node.messages.map { it.toText() } }
            assertFalse(allTexts.any { it.contains(forbiddenB) })
        }
    }

    // =========================================================================
    // 7. P1-14 #5：多步工具执行 + 审批崩溃重开恢复 + 恢复后内部重试 Reset (A->B)
    // =========================================================================

    @Test(timeout = 90_000)
    fun multiStepToolExecutionApprovalCrashReopenAndPostRecoveryResetPreservesToolsAndVersions() = runBlocking {
        withFixture(
            streamOutput = true,
            localTools = listOf(LocalToolOption.TimeInfo, LocalToolOption.AskUser),
        ) { fixture ->
            val conversationId = Uuid.random()
            val step2Entered = CompletableDeferred<Unit>()
            val askInputJson = """{"questions":[{"id":"q1","question":"确认继续执行吗？","selection_type":"text"}]}"""

            val instance1 = fixture.openInstance(
                steps = listOf(
                    // Step 1：自动执行 get_time_info 工具
                    ScriptedAgyStep { _, reqId, _, _, send, _, beginWriteBeforeSend ->
                        beginWriteBeforeSend()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "步骤一查询时间。"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.ToolCallStart("call-time-1", BuiltinToolIds.GET_TIME_INFO, toolCallId = "call-time-1"))
                        send(StreamChunk.ToolCallDelta("call-time-1", inputDelta = "{}"))
                        send(StreamChunk.ToolCallEnd("call-time-1"))
                        send(StreamChunk.Finish("tool_calls", reqId, fixture.model.modelId))
                    },
                    // Step 2：调用需要审批的 ask_user，进入 AWAITING_APPROVAL
                    ScriptedAgyStep { _, reqId, _, _, send, _, beginWriteBeforeSend ->
                        beginWriteBeforeSend()
                        step2Entered.complete(Unit)
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "步骤二请求用户审批。"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.ToolCallStart("call-ask-2", BuiltinToolIds.ASK_USER, toolCallId = "call-ask-2"))
                        send(StreamChunk.ToolCallDelta("call-ask-2", inputDelta = askInputJson))
                        send(StreamChunk.ToolCallEnd("call-ask-2"))
                        send(StreamChunk.Finish("tool_calls", reqId, fixture.model.modelId))
                    },
                )
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "MultiStep-Tool-Approval-Reset",
                    messageNodes = emptyList(),
                )
            )
            instance1.openConversation(conversationId)

            val sendDeferred = instance1.chatService.sendMessage(
                conversationId = conversationId,
                content = listOf(UIMessagePart.Text("先查时间再请我确认，确认后完成答复")),
            )
            assertNotNull(sendDeferred)
            withTimeout(10_000) { sendDeferred!!.await() }

            // 等待 Step 2 进入 AWAITING_APPROVAL 且 Pending ask_user 与已执行 time 工具均已落盘
            awaitGenerationIdle(instance1.chatService, conversationId, providerEntered = step2Entered)
            instance1.awaitDbCommit("Step 1 executed tool and Step 2 pending ask_user persisted") {
                val msg = instance1.repo.getConversationById(conversationId, seedBaseline = false)
                    ?.messageNodes?.getOrNull(1)?.currentMessage
                val tools = msg?.getTools().orEmpty()
                tools.any { it.toolCallId == "call-time-1" && it.isExecuted } &&
                    tools.any { it.toolCallId == "call-ask-2" && it.isPending }
            }
            instance1.awaitPersistenceReleased(conversationId)

            val beforeCrashMsg = checkNotNull(instance1.repo.getConversationById(conversationId, seedBaseline = false))
                .messageNodes[1].currentMessage
            val step1ToolOutputBeforeCrash = beforeCrashMsg.getTools().single { it.toolCallId == "call-time-1" }.output
            assertTrue("Step 1 get_time_info must have non-empty executed output", step1ToolOutputBeforeCrash.isNotEmpty())

            // 冻结崩溃快照并重开到 instance2，验证挂起审批无损恢复
            val snapshotDb = instance1.captureFrozenCrashSnapshotAndTearDown(conversationId) {}

            val step3Entered = CompletableDeferred<Unit>()
            val aPostApprovalText = "审批恢复后-版本Alpha"
            val bPostApprovalText = "审批恢复后-版本Beta"
            val instance2 = fixture.openInstance(
                steps = listOf(
                    // Step 3（审批通过后继续）：内部重试 Reset (A -> B)
                    ScriptedAgyStep { _, reqId, _, _, send, _, beginWriteBeforeSend ->
                        beginWriteBeforeSend()
                        step3Entered.complete(Unit)
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", aPostApprovalText))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", bPostApprovalText))
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Finish("end_turn", reqId, fixture.model.modelId))
                    }
                ),
                targetDbFile = snapshotDb,
            )
            instance2.openConversation(conversationId)
            val recoveredConv = instance2.chatService.getConversationFlow(conversationId).value
            assertTrue("Crash-reopened conversation must report pending approval", recoveredConv.hasPendingApproval)
            val recoveredMsg = recoveredConv.messageNodes[1].currentMessage
            val askPartIndex = recoveredMsg.parts.indexOfFirst { it is UIMessagePart.Tool && it.toolCallId == "call-ask-2" }
            assertTrue("Pending ask_user tool must exist after crash reopen", askPartIndex >= 0)
            val recoveredTimeTool = recoveredMsg.getTools().single { it.toolCallId == "call-time-1" }
            assertTrue("Step 1 executed tool must survive crash reopen", recoveredTimeTool.isExecuted)
            assertEquals(step1ToolOutputBeforeCrash, recoveredTimeTool.output)

            // 审批通过并继续 -> 触发 Step 3 内部重试 Reset (A -> B)
            val approvalStatus = instance2.chatService.submitToolApproval(
                conversationId = conversationId,
                toolCallId = "call-ask-2",
                approved = true,
                answer = "同意继续执行",
                messageId = recoveredMsg.id,
                partIndex = askPartIndex,
            )
            assertEquals(ChatService.ToolApprovalSubmitStatus.ACCEPTED, approvalStatus)
            awaitGenerationIdle(instance2.chatService, conversationId, providerEntered = step3Entered)
            val step3Errors = instance2.chatService.errors.value.filter { it.conversationId == conversationId }
            assertTrue("Post-approval Reset A->B must produce zero errors, got $step3Errors", step3Errors.isEmpty())
            assertEquals("Post-approval continuation must invoke provider exactly once", 1, instance2.provider.invocations.get())

            instance2.closeGracefully()

            // 第三次重开物理快照库，复核双版本 A/B 与步骤一/二工具槽位完整保留且可切版
            val instance3 = fixture.openInstance(steps = emptyList(), targetDbFile = snapshotDb)
            val finalConv = checkNotNull(instance3.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals(2, finalConv.messageNodes.size)
            val finalNode = finalConv.messageNodes[1]
            assertEquals("Post-recovery Reset must preserve both A and B versions", 2, finalNode.messages.size)
            assertEquals("Version B must be selected by default", 1, finalNode.selectIndex)
            val msgA = finalNode.messages[0]
            val msgB = finalNode.messages[1]
            assertNotEquals(msgA.id, msgB.id)
            assertEquals(MessageStopReason.INCOMPLETE, msgA.stopReason)
            assertNull(msgB.stopReason)

            for ((label, msg) in listOf("A" to msgA, "B" to msgB)) {
                val tools = msg.getTools()
                assertEquals("[$label] must preserve both step-1 and step-2 tools", 2, tools.size)
                val t1 = tools.single { it.toolCallId == "call-time-1" }
                val t2 = tools.single { it.toolCallId == "call-ask-2" }
                assertTrue("[$label] step-1 tool must remain executed", t1.isExecuted)
                assertEquals("[$label] step-1 tool output must be unchanged (never re-executed)", step1ToolOutputBeforeCrash, t1.output)
                assertTrue("[$label] step-2 approved tool must be executed", t2.isExecuted)
                assertTrue(
                    "[$label] step-2 tool output must contain user approval answer",
                    t2.output.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("同意继续执行") },
                )
            }
            assertTrue("Version A must contain Alpha text", msgA.toText().contains(aPostApprovalText))
            assertFalse("Version A must not contain Beta text", msgA.toText().contains(bPostApprovalText))
            assertTrue("Version B must contain Beta text", msgB.toText().contains(bPostApprovalText))
            assertFalse("Version B must not contain Alpha text", msgB.toText().contains(aPostApprovalText))

            // 校验切版 B -> A -> B
            instance3.openConversation(conversationId)
            instance3.chatService.selectMessageNode(conversationId, finalNode.id, 0, msgB.id, msgA.id)
            assertEquals(msgA.id, instance3.repo.getConversationById(conversationId, seedBaseline = false)!!.messageNodes[1].currentMessage.id)
            instance3.chatService.selectMessageNode(conversationId, finalNode.id, 1, msgA.id, msgB.id)
            assertEquals(msgB.id, instance3.repo.getConversationById(conversationId, seedBaseline = false)!!.messageNodes[1].currentMessage.id)
        }
    }

    // =========================================================================
    // 8. P1-14 #5：WorkRun 隐藏槽位与 A->B 替换谱系追踪（重置前后与物理重开）
    // =========================================================================

    private data class PreparedMainWorkApprovalRecovery(
        val ledger: WorkLedger,
        val queued: WorkTask,
        val decision: Uuid,
        val isolated: Boolean,
    )

    private suspend fun prepareMainWorkApprovalRecovery(
        instance: IsolatedAgyFixture.AppInstance,
        seededConv: Conversation,
        hiddenPolicy: ContextPolicy,
        userMsg: UIMessage,
        offered: UIMessage,
        backend: String,
        expectedDecisionId: Uuid,
    ): PreparedMainWorkApprovalRecovery {
        val ledger = WorkLedger(instance.db)
        val initialTask = checkNotNull(
            ledger.enqueueStarted(
                WorkLedger.Spec(
                    conversationId = seededConv.id.toString(),
                    anchor = userMsg.id.toString(),
                    role = "main",
                    input = "work-run-hidden-slot",
                    backend = backend,
                ),
                operationId = "op-work-${Uuid.random()}",
            )
        )
        check(
            ledger.storeHistory(
                initialTask,
                JsonInstant.encodeToString(listOf(userMsg, offered)),
                approval = offered,
            )
        )
        check(ledger.awaitApproval(initialTask, offered.id.toString()))
        ledger.freezeOnStart()
        check(ledger.restoreMainApprovals(seededConv, hiddenPolicy).isEmpty())
        val frozen = checkNotNull(ledger.get(initialTask.id))
        val queued = checkNotNull(
            ledger.control(
                frozen.id,
                frozen.attempt,
                frozen.revision,
                "recover-${Uuid.random()}",
                WorkAction.RESUME,
            )
        ).single()
        val decision = checkNotNull(ledger.savedDecision(queued))
        assertEquals(expectedDecisionId, decision)
        val isolated = ledger.isolatedHistory(queued)
        return PreparedMainWorkApprovalRecovery(
            ledger = ledger,
            queued = queued,
            decision = decision,
            isolated = isolated,
        )
    }

    @Test(timeout = 60_000)
    fun workRunHiddenSlotAndAttemptReplacementTrackingAcrossResetAndReopen() = runBlocking {
        withFixture(streamOutput = true) { fixture ->
            val conversationId = Uuid.random()
            val userMsg = UIMessage.user("带隐藏工具槽与私有回执的主工作任务")
            val hiddenTool = UIMessagePart.Tool(
                toolCallId = "call-hidden-0",
                toolName = BuiltinToolIds.GET_TIME_INFO,
                input = """{"slot":0}""",
                output = listOf(UIMessagePart.Text("""{"public":"hidden-slot-0-preserved"}""")),
            )
            val visibleToolPublic = UIMessagePart.Tool(
                toolCallId = "call-visible-1",
                toolName = BuiltinToolIds.GET_TIME_INFO,
                input = """{"slot":1}""",
                output = listOf(UIMessagePart.Text("""{"public":"visible-slot-1-preserved"}""")),
            )
            val privateDeliveryMarker = "WORK-PRIVATE-SECRET-DO-NOT-LEAK"
            val visibleToolPrivate = visibleToolPublic.copy(
                output = visibleToolPublic.output + UIMessagePart.Text(
                    text = privateDeliveryMarker,
                    metadata = buildJsonObject { put(WorkRun.DELIVERY, true) },
                )
            )
            val a1Public = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(hiddenTool, visibleToolPublic),
            )
            val offered = a1Public.copy(
                parts = listOf(
                    hiddenTool.copy(output = emptyList(), approvalState = ToolApprovalState.Pending),
                    visibleToolPrivate,
                ),
            )
            val seededConv = Conversation(
                id = conversationId,
                assistantId = fixture.assistant.id,
                title = "WorkRun-Hidden-Slot-Reset",
                messageNodes = listOf(userMsg.toMessageNode(), a1Public.toMessageNode()),
            )
            val hiddenToolKey = checkNotNull(a1Public.toolGroups().keys.firstOrNull { it.contains("/tool/0/") }) {
                "Expected toolGroup key for slot 0, got ${a1Public.toolGroups().keys}"
            }
            val hiddenPolicy = ContextPolicy(excluded = setOf(hiddenToolKey))
            val afterResetBeforeBVisible = CompletableDeferred<Unit>()
            val allowBVisible = CompletableDeferred<Unit>()
            val alphaText = "WorkRun阶段A正文"
            val betaText = "WorkRun阶段B最终正文"

            val instance1 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { _, reqId, _, _, send, _, beginWriteBeforeSend ->
                        beginWriteBeforeSend()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", alphaText))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        afterResetBeforeBVisible.complete(Unit)
                        allowBVisible.await()
                        send(StreamChunk.TextDelta("2", betaText))
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Finish("end_turn", reqId, fixture.model.modelId))
                    }
                )
            )
            try {
                instance1.repo.insertConversation(seededConv)
                ContextJournal.updatePolicies(
                    conversationId = conversationId,
                    edit = ContextEdit(role = "main", policy = hiddenPolicy, previous = ContextPolicy()),
                    main = seededConv,
                    companion = null,
                )
                val recovery = prepareMainWorkApprovalRecovery(
                    instance = instance1,
                    seededConv = seededConv,
                    hiddenPolicy = hiddenPolicy,
                    userMsg = userMsg,
                    offered = offered,
                    backend = fixture.model.id.toString(),
                    expectedDecisionId = a1Public.id,
                )

                instance1.openConversation(conversationId)

                val workRunRef = AtomicReference<WorkRun?>(null)
                val resume = instance1.appScope.async(Dispatchers.IO) {
                    instance1.chatService.resumeMainWork(
                        id = conversationId,
                        isolatedHistory = recovery.isolated,
                        savedDecision = recovery.decision,
                    ) { generate ->
                        val task = checkNotNull(
                            recovery.ledger.claim(recovery.queued.id, recovery.queued.attempt, recovery.queued.revision)
                        )
                        val workRun = WorkRun(
                            ledger = recovery.ledger,
                            task = task,
                            target = WorkTarget(branch = seededConv.selectedBranch, authorization = "test-auth"),
                            config = CollaborationConfig(),
                            events = recovery.ledger.inbox(task),
                            delivery = null,
                            resuming = false,
                        ) { true }
                        workRunRef.set(workRun)
                        withContext(workRun) {
                            workRun.checkRequest()
                            workRun.files.recording { workRun.recording { generate() } }
                            workRun.failure?.let { error(it) }
                            check(recovery.ledger.finish(task, workRun.body.orEmpty()))
                        }
                    }
                }

                // 确定性屏障：等待 A1 封版落盘且 provider 停在 Reset 后、B 尚未发出可见正文之前
                withTimeout(15_000) {
                    select<Unit> {
                        afterResetBeforeBVisible.onAwait { }
                        resume.onAwait {
                            throw AssertionError("resumeMainWork exited before Reset barrier was reached")
                        }
                    }
                }
                instance1.awaitDbCommit("WorkRun A1 sealed before B visible text") {
                    val msg = instance1.repo.getConversationById(conversationId, seedBaseline = false)
                        ?.messageNodes?.getOrNull(1)?.messages?.singleOrNull()
                    msg != null && msg.toText().contains(alphaText) && msg.stopReason == MessageStopReason.INCOMPLETE
                }
                instance1.awaitPersistenceReleased(conversationId)

                val workRun = checkNotNull(workRunRef.get()) {
                    "Expected claimed WorkRun to be active at Reset barrier"
                }

                // 验证模型输入确实隐藏了 slot 0，同时向模型叠加了 slot 1 的私有回执
                val modelMessages = instance1.provider.snapshotRecordedInputs().single()
                val modelAssistant = modelMessages.last { it.role == MessageRole.ASSISTANT }
                assertEquals(
                    "Model view must expose ONLY visible slot 1 (slot 0 hidden by ContextPolicy)",
                    listOf("call-visible-1"),
                    modelAssistant.getTools().map { it.toolCallId },
                )
                assertTrue(
                    "Model view must receive private delivery part from WorkRun",
                    modelAssistant.getTools().single().output.filterIsInstance<UIMessagePart.Text>()
                        .any { it.text.contains(privateDeliveryMarker) },
                )

                // B 尚未产生可见正文时，Room 不得提前暴露 B 槽位，WorkRun 仅维持 A1 根映射
                val beforeB = checkNotNull(instance1.repo.getConversationById(conversationId, seedBaseline = false))
                assertEquals("Before B visible text, assistant node must hold only A1", 1, beforeB.messageNodes[1].messages.size)
                assertEquals(a1Public.id, workRun.currentStepMap(a1Public.id)?.rootMessageId)

                // 放行 B 可见正文并等待 resumeMainWork 完成
                allowBVisible.complete(Unit)
                withTimeout(20_000) { resume.await() }

                val runErrors = instance1.chatService.errors.value.filter { it.conversationId == conversationId }
                assertTrue("WorkRun hidden-slot Reset must produce zero errors, got $runErrors", runErrors.isEmpty())

                val afterFinish = checkNotNull(instance1.repo.getConversationById(conversationId, seedBaseline = false))
                val msgBId = afterFinish.messageNodes[1].messages[1].id
                assertNotEquals(a1Public.id, msgBId)
                // 验证 WorkRun 在 B 实际落位后注册了 A1 -> B 替换谱系（rootMessageId 指向 A1）
                val bStepMap = checkNotNull(workRun.currentStepMap(msgBId)) {
                    "WorkRun must track StepSlotMap lineage for replacement attempt B"
                }
                assertEquals("WorkRun replacement B must preserve rootMessageId == A1", a1Public.id, bStepMap.rootMessageId)
                assertEquals(2, bStepMap.originalPrefixSize)
                assertEquals(listOf<Int?>(1), bStepMap.projectedPrefixSlots)
                assertNull(bStepMap.originalToModel(0))
                assertEquals(0, bStepMap.originalToModel(1))
                assertEquals(1, bStepMap.modelToOriginal(0))
                assertEquals(2, bStepMap.modelToOriginal(1))

                instance1.closeGracefully()

                // 物理重开 Room 复核：双版本均保留隐藏槽位 0 与公开槽位 1、零私有回执泄漏、WorkLedger 最终历史落盘完整
                verifyReopenedWorkRunHiddenSlotHistory(
                    fixture = fixture,
                    conversationId = conversationId,
                    a1Id = a1Public.id,
                    msgBId = msgBId,
                    alphaText = alphaText,
                    betaText = betaText,
                    privateDeliveryMarker = privateDeliveryMarker,
                    claimedTask = workRun.task,
                )
            } finally {
                runCatching {
                    val currentPolicy = ContextJournal.policy(conversationId, "main")
                    if (currentPolicy != ContextPolicy()) {
                        ContextJournal.updatePolicies(
                            conversationId = conversationId,
                            edit = ContextEdit(role = "main", policy = ContextPolicy(), previous = currentPolicy),
                            main = seededConv,
                            companion = null,
                        )
                    }
                }
            }
        }
    }

    private suspend fun verifyReopenedWorkRunHiddenSlotHistory(
        fixture: IsolatedAgyFixture,
        conversationId: Uuid,
        a1Id: Uuid,
        msgBId: Uuid,
        alphaText: String,
        betaText: String,
        privateDeliveryMarker: String,
        claimedTask: WorkTask,
    ) {
        val instance2 = fixture.openInstance(steps = emptyList())
        val reopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
        val node = reopened.messageNodes[1]
        assertEquals("Reopened node must contain [A1, B]", 2, node.messages.size)
        assertEquals("Reopened node must select B", 1, node.selectIndex)
        val reopenedA1 = node.messages[0]
        val reopenedB = node.messages[1]
        assertEquals(a1Id, reopenedA1.id)
        assertEquals(msgBId, reopenedB.id)
        assertEquals(MessageStopReason.INCOMPLETE, reopenedA1.stopReason)
        assertNull(reopenedB.stopReason)
        assertTrue(reopenedA1.toText().contains(alphaText))
        assertFalse(reopenedA1.toText().contains(betaText))
        assertTrue(reopenedB.toText().contains(betaText))
        assertFalse(reopenedB.toText().contains(alphaText))

        for ((label, msg) in listOf("A1" to reopenedA1, "B" to reopenedB)) {
            val tools = msg.getTools()
            assertEquals("[$label] must preserve BOTH hidden slot 0 and visible slot 1", listOf("call-hidden-0", "call-visible-1"), tools.map { it.toolCallId })
            assertTrue(
                "[$label] hidden slot 0 output must be intact",
                tools[0].output.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("hidden-slot-0-preserved") },
            )
            assertTrue(
                "[$label] visible slot 1 public output must be intact",
                tools[1].output.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("visible-slot-1-preserved") },
            )
            assertFalse(
                "[$label] public Room message text must NEVER leak private WorkRun delivery",
                msg.toText().contains(privateDeliveryMarker) ||
                    tools.flatMap { it.output }.filterIsInstance<UIMessagePart.Text>().any { it.text.contains(privateDeliveryMarker) },
            )
            assertFalse(
                "[$label] public Room message JSON must NEVER leak private WorkRun delivery",
                JsonInstant.encodeToString(msg).contains(privateDeliveryMarker),
            )
        }

        // 验证物理重开后 WorkLedger 最终私有历史包含 B 及其完整私有回执与隐藏槽位（私有回执仅出现一次）
        val reopenedLedgerHistory = checkNotNull(WorkLedger(instance2.db).historyMessages(claimedTask))
        val ledgerFinalAssistant = reopenedLedgerHistory.last { it.role == MessageRole.ASSISTANT }
        assertEquals("WorkLedger final history must track replacement B", msgBId, ledgerFinalAssistant.id)
        assertEquals(listOf("call-hidden-0", "call-visible-1"), ledgerFinalAssistant.getTools().map { it.toolCallId })
        val slot1PrivateMatches = ledgerFinalAssistant.getTools()[1].output
            .filterIsInstance<UIMessagePart.Text>()
            .count { it.text.contains(privateDeliveryMarker) }
        assertEquals(
            "WorkLedger final private history slot 1 must preserve private delivery part exactly once",
            1,
            slot1PrivateMatches,
        )
        val allPrivateMatches = ledgerFinalAssistant.getTools()
            .flatMap { it.output }
            .filterIsInstance<UIMessagePart.Text>()
            .count { it.text.contains(privateDeliveryMarker) }
        assertEquals(
            "WorkLedger final assistant must contain private delivery marker exactly once",
            1,
            allPrivateMatches,
        )

        // 校验重开后切版 B -> A1 -> B
        instance2.openConversation(conversationId)
        instance2.chatService.selectMessageNode(conversationId, node.id, 0, reopenedB.id, reopenedA1.id)
        assertEquals(reopenedA1.id, instance2.repo.getConversationById(conversationId, seedBaseline = false)!!.messageNodes[1].currentMessage.id)
        instance2.chatService.selectMessageNode(conversationId, node.id, 1, reopenedA1.id, reopenedB.id)
        assertEquals(reopenedB.id, instance2.repo.getConversationById(conversationId, seedBaseline = false)!!.messageNodes[1].currentMessage.id)
    }

    // =========================================================================
    // 9. P1-14 #5：提交后抛错回读（普通尾部 verifyPostWriteFailure & 历史 verifyReplyPlanStaged）
    // =========================================================================

    @Test(timeout = 60_000)
    fun postCommitThrowReadbackAdoptsDurableRevisionWithoutDuplicatingOrLosingAttempt() = runBlocking {
        // Part A：普通尾部 A 封版提交完成后在 endTransaction() 之后抛 IOException -> 回读采纳持久版本并顺利完成 B
        withFixture(streamOutput = true) { fixture ->
            val conversationId = Uuid.random()
            val hooks = DbFaultHooks()
            val injectedCount = AtomicInteger(0)
            val allowReset = CompletableDeferred<Unit>()
            val writeRef = AtomicReference<WriteBeforeSendReceipt?>(null)
            val aInitial = "提交后抛错A初稿"
            val aFull = aInitial + "——封版尾"
            val bText = "回读采纳后顺利提交的B"

            val instance1 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { _, reqId, _, _, send, _, beginWriteBeforeSend ->
                        writeRef.set(beginWriteBeforeSend())
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", aInitial))
                        allowReset.await()
                        send(StreamChunk.TextDelta("1", "——封版尾"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", bText))
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Finish("end_turn", reqId, fixture.model.modelId))
                    }
                ),
                hooks = hooks,
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "PostCommit-Readback-Tail",
                    messageNodes = emptyList(),
                )
            )
            instance1.openConversation(conversationId)

            val sendDeferred = instance1.chatService.sendMessage(
                conversationId = conversationId,
                content = listOf(UIMessagePart.Text("验证提交后抛错回读")),
            )
            assertNotNull(sendDeferred)
            withTimeout(10_000) { sendDeferred!!.await() }

            instance1.awaitDbCommit("Initial A preview committed before arming post-commit throw") {
                instance1.repo.getConversationById(conversationId, seedBaseline = false)
                    ?.messageNodes?.getOrNull(1)?.currentMessage?.toText() == aInitial
            }
            instance1.awaitPersistenceReleased(conversationId)

            val revBeforeASeal = checkNotNull(instance1.repo.getConversationById(conversationId, seedBaseline = false)).revision
            // 仅对 A 封版那一次 updateCas 事务在 SQLite commit 之后注入一次 IOException
            hooks.postCommitThrowPredicate.set { id, expectedRev ->
                if (id == conversationId.toString() && expectedRev == revBeforeASeal && injectedCount.compareAndSet(0, 1)) {
                    IOException("Injected post-commit failure after SQLite endTransaction commit")
                } else null
            }

            allowReset.complete(Unit)
            awaitGenerationIdle(instance1.chatService, conversationId)

            assertEquals("Post-commit IOException must have been injected exactly once", 1, injectedCount.get())
            val errors = instance1.chatService.errors.value.filter { it.conversationId == conversationId }
            assertTrue("Post-commit readback must absorb committed write cleanly with zero errors, got $errors", errors.isEmpty())
            assertEquals("Post-commit readback must not re-invoke provider", 1, instance1.provider.invocations.get())

            val writeInfo = checkNotNull(writeRef.get())
            val sendKey = awaitChatSendKey(instance1, conversationId, Uuid.parse(checkNotNull(writeInfo.operationKey)))
            assertEquals("APPLIED", instance1.db.operationReceiptDao().get(sendKey)?.phase)
            instance1.closeGracefully()

            val instance2 = fixture.openInstance(steps = emptyList())
            val reopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals(2, reopened.messageNodes.size)
            val node = reopened.messageNodes[1]
            assertEquals("Readback must not duplicate or lose attempts (exact [A, B])", 2, node.messages.size)
            assertEquals(1, node.selectIndex)
            assertEquals(aFull, node.messages[0].toText())
            assertEquals(MessageStopReason.INCOMPLETE, node.messages[0].stopReason)
            assertEquals(bText, node.messages[1].toText())
            assertNull(node.messages[1].stopReason)
        }

        // Part B：历史重答 stageReplyPlan 提交后抛 IOException -> verifyReplyPlanStaged 回读采纳并顺利完成 B 提交
        withFixture(streamOutput = false) { fixture ->
            val conversationId = Uuid.random()
            val hooks = DbFaultHooks()
            val injectedCount = AtomicInteger(0)
            val nodeU1 = UIMessage.user("历史回读第一问").toMessageNode()
            val nodeN = UIMessage.assistant("历史回读原选X").toMessageNode()
            val msgX = nodeN.currentMessage
            val nodeU2 = UIMessage.user("历史回读旧尾问").toMessageNode()
            val nodeH = UIMessage.assistant("历史回读旧尾答H").toMessageNode()
            val providerEntered = CompletableDeferred<Unit>()
            val aText = "历史提交后抛错A"
            val bText = "历史回读后成功B"

            val instance1 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { _, reqId, _, _, send, _, beginWriteBeforeSend ->
                        beginWriteBeforeSend()
                        providerEntered.complete(Unit)
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", aText))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", bText))
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Finish("end_turn", reqId, fixture.model.modelId))
                    }
                ),
                hooks = hooks,
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "PostCommit-Readback-Historical",
                    messageNodes = listOf(nodeU1, nodeN, nodeU2, nodeH),
                )
            )
            instance1.openConversation(conversationId)
            val baseRev = checkNotNull(instance1.repo.getConversationById(conversationId, seedBaseline = false)).revision
            hooks.postCommitThrowPredicate.set { id, expectedRev ->
                if (id == conversationId.toString() && expectedRev == baseRev && injectedCount.compareAndSet(0, 1)) {
                    IOException("Injected post-commit failure on historical stageReplyPlan")
                } else null
            }

            val regenOp = Uuid.random()
            instance1.chatService.regenerateAtMessage(
                conversationId = conversationId,
                message = msgX,
                operationId = regenOp,
            )
            awaitGenerationIdle(instance1.chatService, conversationId, providerEntered = providerEntered)

            assertEquals("Historical stageReplyPlan post-commit throw must fire once", 1, injectedCount.get())
            val errors = instance1.chatService.errors.value.filter { it.conversationId == conversationId }
            assertTrue("Historical verifyReplyPlanStaged must recover with zero errors, got $errors", errors.isEmpty())
            assertEquals("APPLIED", instance1.repo.operationReceipt("reply:$conversationId:$regenOp")?.phase)
            instance1.closeGracefully()

            val instance2 = fixture.openInstance(steps = emptyList())
            val reopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            val anchor = reopened.messageNodes[1]
            assertEquals("Historical readback must preserve exact [X, A, B]", 3, anchor.messages.size)
            assertEquals(bText, anchor.currentMessage.toText())
            assertTrue(anchor.messages.any { it.toText() == aText && it.stopReason == MessageStopReason.INCOMPLETE })
        }
    }

    // =========================================================================
    // 10. P1-14 #5：存储不足 SQLiteFullException 故障注入（保住已封版 A、拒绝假成功）
    // =========================================================================

    @Test(timeout = 60_000)
    fun sqliteFullExceptionDuringBCheckpointSurfacesErrorPreservesSealedAAndNeverMarksApplied() = runBlocking {
        withFixture(streamOutput = true) { fixture ->
            val conversationId = Uuid.random()
            val hooks = DbFaultHooks()
            val allowBStream = CompletableDeferred<Unit>()
            val writeRef = AtomicReference<WriteBeforeSendReceipt?>(null)
            val fullInjections = AtomicInteger(0)
            val aText = "已耐久封版的Attempt-A"
            val failedBText = "磁盘满时绝不能假装落盘的B"

            val instance1 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { _, reqId, _, _, send, _, beginWriteBeforeSend ->
                        writeRef.set(beginWriteBeforeSend())
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", aText))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        allowBStream.await()
                        send(StreamChunk.TextDelta("2", failedBText))
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Finish("end_turn", reqId, fixture.model.modelId))
                    }
                ),
                hooks = hooks,
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "SQLiteFull-On-B",
                    messageNodes = emptyList(),
                )
            )
            instance1.openConversation(conversationId)

            val sendDeferred = instance1.chatService.sendMessage(
                conversationId = conversationId,
                content = listOf(UIMessagePart.Text("模拟B落盘时磁盘满")),
            )
            assertNotNull(sendDeferred)
            withTimeout(10_000) { sendDeferred!!.await() }

            // 等待 A 耐久封版并释放 persistenceMutex
            instance1.awaitDbCommit("Attempt A durably sealed before arming SQLiteFullException") {
                val msg = instance1.repo.getConversationById(conversationId, seedBaseline = false)
                    ?.messageNodes?.getOrNull(1)?.messages?.singleOrNull()
                msg != null && msg.toText() == aText && msg.stopReason == MessageStopReason.INCOMPLETE && msg.finishedAt != null
            }
            instance1.awaitPersistenceReleased(conversationId)

            val sealedARev = checkNotNull(instance1.repo.getConversationById(conversationId, seedBaseline = false)).revision
            // 从此刻起对所有后续对话写入（B 的检查点、定稿与收尾保存）注入真实的 SQLiteFullException
            hooks.beforeUpdateCas.set { id, expectedRev ->
                if (id == conversationId.toString() && expectedRev >= sealedARev) {
                    fullInjections.incrementAndGet()
                    throw SQLiteFullException("database or disk is full (injected)")
                }
            }

            allowBStream.complete(Unit)
            awaitGenerationIdle(instance1.chatService, conversationId)

            assertTrue("SQLiteFullException must have been injected on B writes", fullInjections.get() >= 1)
            val errors = instance1.chatService.errors.value.filter { it.conversationId == conversationId }
            assertTrue("SQLiteFullException must be surfaced to chatService.errors, got $errors", errors.isNotEmpty())
            assertTrue(
                "Surfaced error must retain SQLiteFullException cause, got ${errors.map { it.error }}",
                errors.any { it.error.hasCauseOfType<SQLiteFullException>() },
            )
            assertEquals("Storage failure must never auto-retry provider", 1, instance1.provider.invocations.get())

            val writeInfo = checkNotNull(writeRef.get())
            val sendKey = awaitChatSendKey(instance1, conversationId, Uuid.parse(checkNotNull(writeInfo.operationKey)))
            val receiptAfterFull = checkNotNull(instance1.db.operationReceiptDao().get(sendKey))
            assertNotEquals("Disk-full send must NEVER be marked APPLIED", "APPLIED", receiptAfterFull.phase)
            assertEquals("Disk-full post-write send must settle to UNCONFIRMED", "UNCONFIRMED", receiptAfterFull.phase)

            instance1.closeGracefully()

            // 重开物理 DB 复核：先前已封版的 Attempt A 完整无损，B 未落盘，收据绝非 APPLIED
            val instance2 = fixture.openInstance(steps = emptyList())
            val reopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals(2, reopened.messageNodes.size)
            val node = reopened.messageNodes[1]
            assertEquals("Only previously sealed A must exist in Room after B SQLiteFullException", 1, node.messages.size)
            assertEquals(0, node.selectIndex)
            assertEquals(aText, node.currentMessage.toText())
            assertEquals(MessageStopReason.INCOMPLETE, node.currentMessage.stopReason)
            assertNotNull(node.currentMessage.finishedAt)
            assertEquals("UNCONFIRMED", instance2.db.operationReceiptDao().get(sendKey)?.phase)
        }
    }

    // =========================================================================
    // 11. P1-14 #5（R2A 关键不变量实库验收）：P0-3 拆分 <think> 回滚、P1-4 并发配置恢复、P1-1 max_tokens 续写失败
    // =========================================================================

    @Test(timeout = 60_000)
    fun splitThinkTagAfterARollsBackProvisionalSlotLeavingASelectedWithZeroBOnRoomReopen() = runBlocking {
        withFixture(streamOutput = true) { fixture ->
            val conversationId = Uuid.random()
            val allowThinkBody = CompletableDeferred<Unit>()
            val aText = "可见正文A-不被纯思考抢槽"

            val instance1 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { _, reqId, _, _, send, _, beginWriteBeforeSend ->
                        beginWriteBeforeSend()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", aText))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", "<"))
                        allowThinkBody.await()
                        send(StreamChunk.TextDelta("2", "think>secret internal reasoning</think>"))
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Finish("end_turn", reqId, fixture.model.modelId))
                    }
                )
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "R2A-SplitThink-Room",
                    messageNodes = emptyList(),
                )
            )
            instance1.openConversation(conversationId)

            val sendDeferred = instance1.chatService.sendMessage(
                conversationId = conversationId,
                content = listOf(UIMessagePart.Text("验证拆分think标签回滚")),
            )
            assertNotNull(sendDeferred)
            withTimeout(10_000) { sendDeferred!!.await() }

            // 确定性屏障：等内存态出现试探性 '<' 预览槽后，再放行后续 think>secret</think>
            instance1.awaitConversationState(conversationId, "provisional '<' preview slot visible in memory") { conv ->
                val node = conv.messageNodes.getOrNull(1)
                node != null && node.messages.size == 2 && node.currentMessage.toText() == "<"
            }
            allowThinkBody.complete(Unit)
            awaitGenerationIdle(instance1.chatService, conversationId)
            instance1.closeGracefully()

            // 重开物理 DB 核对：A 保持唯一选中且 INCOMPLETE，Room 内绝无纯思考 B 槽位
            val instance2 = fixture.openInstance(steps = emptyList())
            val reopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            val node = reopened.messageNodes[1]
            assertEquals("Pure-thinking B after split '<' must leave ZERO B slot in Room", 1, node.messages.size)
            assertEquals("A must stay selected in Room", 0, node.selectIndex)
            assertEquals(aText, node.currentMessage.toText())
            assertEquals(MessageStopReason.INCOMPLETE, node.currentMessage.stopReason)
        }
    }

    @Test(timeout = 60_000)
    fun concurrentConfigRestoreDuringProvisionalBPreservesIncompleteProjectionOnRoomReopen() = runBlocking {
        withFixture(streamOutput = true) { fixture ->
            val conversationId = Uuid.random()
            val allowFinishB = CompletableDeferred<Unit>()
            val aText = "并发配置恢复测试-版本A"
            val bText = "并发配置恢复测试-进行中版本B"

            val instance1 = fixture.openInstance(
                steps = listOf(
                    ScriptedAgyStep { _, reqId, _, _, send, _, beginWriteBeforeSend ->
                        beginWriteBeforeSend()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", aText))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", bText))
                        allowFinishB.await()
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Finish("end_turn", reqId, fixture.model.modelId))
                    }
                )
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "Initial-Title",
                    messageNodes = emptyList(),
                )
            )
            instance1.openConversation(conversationId)

            val sendDeferred = instance1.chatService.sendMessage(
                conversationId = conversationId,
                content = listOf(UIMessagePart.Text("验证并发配置恢复保留B的INCOMPLETE投影")),
            )
            assertNotNull(sendDeferred)
            withTimeout(10_000) { sendDeferred!!.await() }

            instance1.awaitDbCommit("Provisional B checkpointed on disk alongside A") {
                val node = instance1.repo.getConversationById(conversationId, seedBaseline = false)
                    ?.messageNodes?.getOrNull(1)
                node != null && node.messages.size == 2 && node.messages[1].toText() == bText
            }
            instance1.awaitPersistenceReleased(conversationId)

            // 内存态 B 正在流式输出 stopReason == null，磁盘态为 INCOMPLETE
            assertNull(instance1.chatService.getConversationFlow(conversationId).value.messageNodes[1].messages[1].stopReason)
            assertEquals(
                MessageStopReason.INCOMPLETE,
                instance1.repo.getConversationById(conversationId, seedBaseline = false)!!.messageNodes[1].messages[1].stopReason,
            )

            // 在 B 仍为 provisional 期间并发执行 restoreConfigurationConversation 写标题
            instance1.chatService.restoreConfigurationConversation(conversationId) { it.copy(title = "Restored-During-B") }
            val diskAfterRestore = checkNotNull(instance1.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals("Restored-During-B", diskAfterRestore.title)
            assertEquals(
                "Concurrent restoreConfigurationConversation must preserve B's on-disk INCOMPLETE projection",
                MessageStopReason.INCOMPLETE,
                diskAfterRestore.messageNodes[1].messages[1].stopReason,
            )
            assertNull(
                "In-memory provisional B must keep stopReason == null while streaming",
                instance1.chatService.getConversationFlow(conversationId).value.messageNodes[1].messages[1].stopReason,
            )

            // 同时取一张此刻的崩溃快照重开复核，再回到主实例完成 B 并重开复核
            val midCrashSnapshot = File(fixture.rootDir, "crash-reopen-p14-${Uuid.random()}.db")
            try {
                withContext(Dispatchers.IO) {
                    instance1.targetDbFile.copyTo(midCrashSnapshot, overwrite = true)
                    File("${instance1.targetDbFile.absolutePath}-wal").takeIf { it.exists() }
                        ?.copyTo(File("${midCrashSnapshot.absolutePath}-wal"), overwrite = true)
                    File("${instance1.targetDbFile.absolutePath}-shm").takeIf { it.exists() }
                        ?.copyTo(File("${midCrashSnapshot.absolutePath}-shm"), overwrite = true)
                }
                val snapInstance = fixture.openInstance(steps = emptyList(), targetDbFile = midCrashSnapshot)
                val snapReopened = checkNotNull(snapInstance.repo.getConversationById(conversationId, seedBaseline = false))
                assertEquals("Restored-During-B", snapReopened.title)
                assertEquals(MessageStopReason.INCOMPLETE, snapReopened.messageNodes[1].messages[1].stopReason)
                snapInstance.closeGracefully()
            } finally {
                midCrashSnapshot.delete()
                File("${midCrashSnapshot.absolutePath}-wal").delete()
                File("${midCrashSnapshot.absolutePath}-shm").delete()
            }

            // 放行 B 正常完结 -> 重开复核 B 清除 INCOMPLETE 且标题保留
            allowFinishB.complete(Unit)
            awaitGenerationIdle(instance1.chatService, conversationId)
            instance1.closeGracefully()

            val instance2 = fixture.openInstance(steps = emptyList())
            val finalReopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals("Restored-During-B", finalReopened.title)
            assertEquals(2, finalReopened.messageNodes[1].messages.size)
            assertEquals(MessageStopReason.INCOMPLETE, finalReopened.messageNodes[1].messages[0].stopReason)
            assertNull("Completed B must clear provisional INCOMPLETE on disk", finalReopened.messageNodes[1].messages[1].stopReason)
        }
    }

    @Test(timeout = 60_000)
    fun managedAgyMaxTokensAutoContinuationFailurePreservesOriginalDraftAndMaxTokensOnRoomReopen() = runBlocking {
        withFixture(
            streamOutput = true,
            collaboration = CollaborationConfig(autoContinue = true),
        ) { fixture ->
            val conversationId = Uuid.random()
            val stepCount = AtomicInteger(0)
            val originalDraft = "这是一段达到输出上限被明确截断的完整草稿内容，自动续写失败后必须原样保留并维持截断停因。"
            val unverifiedSuffix = "这段未核实的续写碎片绝不可并入原稿"

            val instance1 = fixture.openInstance(
                steps = listOf(
                    // Step 1：明确 max_tokens 触发受管 AGY 自动续写
                    ScriptedAgyStep { _, reqId, _, _, send, _, beginWriteBeforeSend ->
                        stepCount.incrementAndGet()
                        beginWriteBeforeSend()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", originalDraft))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Usage(UsageUpdate(promptTokens = 100, completionTokens = 50, totalTokens = 150)))
                        send(StreamChunk.Finish("max_tokens", reqId, fixture.model.modelId))
                    },
                    // Step 2：自动续写吐出未核后缀后以内容安全失败
                    ScriptedAgyStep { _, _, _, _, send, _, beginWriteBeforeSend ->
                        stepCount.incrementAndGet()
                        beginWriteBeforeSend()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", unverifiedSuffix))
                        throw CliContentSafetyException()
                    },
                )
            )
            instance1.repo.insertConversation(
                Conversation(
                    id = conversationId,
                    assistantId = fixture.assistant.id,
                    title = "R2A-MaxTokens-AutoContinue-Fail",
                    messageNodes = emptyList(),
                )
            )
            instance1.openConversation(conversationId)

            val sendDeferred = instance1.chatService.sendMessage(
                conversationId = conversationId,
                content = listOf(UIMessagePart.Text("请输出超长文本测试max_tokens自动续写失败")),
            )
            assertNotNull(sendDeferred)
            withTimeout(10_000) { sendDeferred!!.await() }
            awaitGenerationIdle(instance1.chatService, conversationId)

            assertEquals("Auto-continuation must execute initial + continuation steps", 2, stepCount.get())
            instance1.closeGracefully()

            // 重开物理 DB 核对：原稿完整无未核后缀污染，且保留 MessageStopReason.MAX_TOKENS
            val instance2 = fixture.openInstance(steps = emptyList())
            val reopened = checkNotNull(instance2.repo.getConversationById(conversationId, seedBaseline = false))
            assertEquals(2, reopened.messageNodes.size)
            val node = reopened.messageNodes[1]
            assertEquals("Failed auto-continuation must keep single draft version", 1, node.messages.size)
            val msg = node.currentMessage
            assertEquals("Original draft body must be preserved verbatim", originalDraft, msg.toText())
            assertFalse("Unverified continuation suffix must never be appended", msg.toText().contains(unverifiedSuffix))
            assertEquals(
                "Persisted draft must preserve MessageStopReason.MAX_TOKENS after reopen",
                MessageStopReason.MAX_TOKENS,
                msg.stopReason,
            )
        }
    }
}

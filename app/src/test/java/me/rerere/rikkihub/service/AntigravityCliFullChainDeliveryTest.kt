package me.rerere.rikkihub.service

import android.app.Application
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Resources
import android.database.Cursor
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.claudelife.ClaudeLifeManager
import me.rerere.rikkihub.data.ai.GenerationChunk
import me.rerere.rikkihub.data.ai.GenerationLoop
import me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkihub.data.ai.MemoryConsolidationWorker
import me.rerere.rikkihub.data.ai.StatusStringResolver
import me.rerere.rikkihub.data.ai.TranslationHandler
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.UsageTestDAO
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
import me.rerere.rikkihub.data.board.BoardAgent
import me.rerere.rikkihub.data.board.BoardTemplates
import me.rerere.rikkihub.data.board.BoardWorker
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.board.CompanionReport
import me.rerere.rikkihub.data.board.InMemoryBoardStewardDAO
import me.rerere.rikkihub.data.cli.AGY_CONTENT_SAFETY_ERROR
import me.rerere.rikkihub.data.cli.AcpSessionManager
import me.rerere.rikkihub.data.cli.AgyProviderAttempt
import me.rerere.rikkihub.data.cli.AntigravityCliProvider
import me.rerere.rikkihub.data.cli.AntigravityCliRuntime
import me.rerere.rikkihub.data.cli.CliCatalogStore
import me.rerere.rikkihub.data.cli.CliContentSafetyException
import me.rerere.rikkihub.data.cli.CliHistory
import me.rerere.rikkihub.data.datastore.NetworkSetting
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.dao.AttachmentRetentionDAO
import me.rerere.rikkihub.data.db.dao.BoardDAO
import me.rerere.rikkihub.data.db.dao.ConversationDAO
import me.rerere.rikkihub.data.db.dao.ConversationInvalidationRow
import me.rerere.rikkihub.data.db.dao.FavoriteDAO
import me.rerere.rikkihub.data.db.dao.FolderDAO
import me.rerere.rikkihub.data.db.dao.ManagedFileDAO
import me.rerere.rikkihub.data.db.dao.MessageNodeDAO
import me.rerere.rikkihub.data.db.dao.NoteDAO
import me.rerere.rikkihub.data.db.dao.OperationReceiptDAO
import me.rerere.rikkihub.data.db.dao.ReplyTailDAO
import me.rerere.rikkihub.data.db.dao.WorkDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.BoardStewardMessageEntity
import me.rerere.rikkihub.data.db.entity.ChatSendInputEntity
import me.rerere.rikkihub.data.db.entity.ConversationEntity
import me.rerere.rikkihub.data.db.entity.FavoriteEntity
import me.rerere.rikkihub.data.db.entity.ManagedFileEntity
import me.rerere.rikkihub.data.db.entity.MessageNodeEntity
import me.rerere.rikkihub.data.db.entity.OperationReceiptEntity
import me.rerere.rikkihub.data.db.entity.ReplyChoiceEntity
import me.rerere.rikkihub.data.db.entity.ReplyContextPartEntity
import me.rerere.rikkihub.data.db.entity.ReplyTailEntity
import me.rerere.rikkihub.data.db.entity.ReplyTailNodeEntity
import me.rerere.rikkihub.data.db.entity.ReplyTurnEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.fts.MessageFtsManager
import me.rerere.rikkihub.data.event.AppEventBus
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.data.mutation.ConversationBusyException
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.FakeMemoryDAO
import me.rerere.rikkihub.data.repository.FilesRepository
import me.rerere.rikkihub.data.repository.FolderRepository
import me.rerere.rikkihub.data.repository.LightConversationEntity
import me.rerere.rikkihub.data.repository.MemoryRepository
import me.rerere.rikkihub.data.repository.NoteRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.tts.provider.TTSManager
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceSubprocess
import me.rerere.workspace.WorkspaceSubprocessRequest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.lang.reflect.Proxy
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

internal class RealChatServiceTestHarness(
    private val rootDir: File,
    val streamOutput: Boolean = true,
    private val autoContinue: Boolean = false,
    private val collaboration: CollaborationConfig? = null,
    private val customAgyProvider: Provider<ProviderSetting.AntigravityCli>? = null,
    private val acpPromptHandler: ((AcpPromptHandle) -> Unit)? = null,
    private val enableBoardSteward: Boolean = false,
    private val localToolOptions: List<LocalToolOption> = emptyList(),
) {
    class AcpPromptHandle(
        val promptId: String,
        val sessionId: String,
        val cancelReceived: CompletableDeferred<Unit>,
        private val writeLine: (String) -> Unit,
    ) {
        fun sendText(messageId: String, text: String) {
            writeLine(
                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"$sessionId","update":{"sessionUpdate":"agent_message_chunk","messageId":"$messageId","content":{"type":"text","text":${Json.encodeToString(text)}}}}}"""
            )
        }

        fun sendUsage(inputTokens: Int, outputTokens: Int, totalTokens: Int? = null) {
            val totalPart = totalTokens?.let { ""","totalTokens":$it""" }.orEmpty()
            writeLine(
                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"$sessionId","update":{"sessionUpdate":"usage_update","inputTokens":$inputTokens,"outputTokens":$outputTokens$totalPart}}}"""
            )
        }

        fun sendResult(stopReason: String) {
            writeLine("""{"jsonrpc":"2.0","id":$promptId,"result":{"stopReason":"$stopReason"}}""")
        }
    }

    private class ScriptedAcpSubprocess(
        private val onPrompt: (AcpPromptHandle) -> Unit,
    ) : WorkspaceSubprocess {
        private val clientToAgentIn = PipedInputStream(128 * 1024)
        override val stdin: OutputStream = PipedOutputStream(clientToAgentIn)
        private val agentToClientOut = PipedOutputStream()
        override val stdout: InputStream = PipedInputStream(agentToClientOut, 128 * 1024)
        override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))

        private val closedFlag = AtomicBoolean(false)
        private val exited = CompletableDeferred<Int>()
        private val writeLock = Any()
        private val activeCancels = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

        override val exitCode: Int? get() = if (exited.isCompleted) 0 else null
        override val isAlive: Boolean get() = !closedFlag.get()

        private fun writeLine(line: String) {
            synchronized(writeLock) {
                if (closedFlag.get()) return
                agentToClientOut.write((line + "\n").toByteArray(Charsets.UTF_8))
                agentToClientOut.flush()
            }
        }

        init {
            thread(isDaemon = true, name = "full-chain-fake-acp") {
                try {
                    val reader = BufferedReader(InputStreamReader(clientToAgentIn, Charsets.UTF_8))
                    var channel = 0
                    while (!closedFlag.get()) {
                        val line = reader.readLine() ?: break
                        val obj = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                        val method = obj["method"]?.jsonPrimitive?.content
                        val id = obj["id"]?.toString()
                        when (method) {
                            "initialize" -> {
                                writeLine(
                                    """{"jsonrpc":"2.0","id":$id,"result":{"agentInfo":{"name":"antigravity","version":"1.6.7"},"agentCapabilities":{"promptCapabilities":{"embeddedContext":true},"sessionCapabilities":{"close":{}},"_meta":{"antigravity":{"systemPrompt":{"append":true}}}},"authMethods":[]}}"""
                                )
                            }
                            "session/new" -> {
                                channel++
                                val sid = "full-chain-sess-$channel"
                                writeLine(
                                    """{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"$sid","configOptions":[{"id":"model","name":"Model","type":"select","category":"model","currentValue":"m1","options":[{"value":"m1","name":"AGY Full Chain Model"}]}]}}"""
                                )
                            }
                            "session/set_config_option" -> {
                                val sid = obj["params"]?.jsonObject?.get("sessionId")?.jsonPrimitive?.content ?: "full-chain-sess-$channel"
                                val value = obj["params"]?.jsonObject?.get("value")?.jsonPrimitive?.content ?: "m1"
                                writeLine(
                                    """{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"$sid","configOptions":[{"id":"model","name":"Model","type":"select","category":"model","currentValue":"$value","options":[{"value":"m1","name":"AGY Full Chain Model"}]}]}}"""
                                )
                            }
                            "session/close" -> {
                                writeLine("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                            }
                            "session/cancel" -> {
                                val sid = obj["params"]?.jsonObject?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                                activeCancels[sid]?.complete(Unit)
                            }
                            "session/prompt" -> {
                                val sid = obj["params"]?.jsonObject?.get("sessionId")?.jsonPrimitive?.content ?: "full-chain-sess-$channel"
                                val cancelDeferred = CompletableDeferred<Unit>()
                                activeCancels[sid] = cancelDeferred
                                val handle = AcpPromptHandle(
                                    promptId = checkNotNull(id),
                                    sessionId = sid,
                                    cancelReceived = cancelDeferred,
                                    writeLine = ::writeLine,
                                )
                                thread(isDaemon = true, name = "full-chain-prompt-$id") {
                                    try {
                                        onPrompt(handle)
                                    } finally {
                                        activeCancels.remove(sid, cancelDeferred)
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    closedFlag.set(true)
                    activeCancels.values.forEach { it.complete(Unit) }
                    runCatching { agentToClientOut.close() }
                    exited.complete(0)
                }
            }
        }

        override fun close() {
            if (closedFlag.compareAndSet(false, true)) {
                activeCancels.values.forEach { it.complete(Unit) }
                runCatching { stdin.close() }
                runCatching { clientToAgentIn.close() }
                runCatching { agentToClientOut.close() }
                exited.complete(0)
            }
        }

        override suspend fun awaitExit(): Int = exited.await()

        override suspend fun awaitClosed(timeoutMillis: Long): Boolean =
            exited.isCompleted || withTimeoutOrNull(timeoutMillis) {
                exited.await()
                true
            } == true
    }

    @Suppress("DEPRECATION")
    private class FakeResources : Resources(null, null, null) {
        override fun getString(id: Int): String = "res:$id"
        override fun getString(id: Int, vararg formatArgs: Any?): String =
            "res:$id:${formatArgs.joinToString(",")}"
    }

    private class FakeApp(private val baseDir: File) : Application() {
        private val res = FakeResources()
        private val files = File(baseDir, "files").apply { mkdirs() }
        private val cache = File(baseDir, "cache").apply { mkdirs() }
        private val noBackup = File(baseDir, "no_backup").apply { mkdirs() }

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getCacheDir(): File = cache
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getResources(): Resources = res
        override fun getSystemService(name: String): Any? = null
        override fun registerComponentCallbacks(callback: ComponentCallbacks?) = Unit
    }

    class InMemoryDb {
        private val txPool = Executors.newSingleThreadExecutor()
        val conversationsFlow = MutableStateFlow<Map<String, ConversationEntity>>(emptyMap())
        val nodeRows = HashMap<String, MutableList<MessageNodeEntity>>()
        private val nodeRowIds = HashMap<String, Long>()
        private var nextNodeRowId = 0L
        val favorites = HashMap<String, FavoriteEntity>()
        val receipts = HashMap<String, OperationReceiptEntity>()
        val chatSendInputs = LinkedHashMap<String, ChatSendInputEntity>()
        private var nextChatSendPos = 0L
        val replyTails = HashMap<Pair<String, String>, ReplyTailEntity>()
        val replyChoices = HashMap<Triple<String, String, String>, ReplyChoiceEntity>()
        val replyMembers = HashMap<Pair<String, String>, ReplyTailNodeEntity>()
        val replyTurns = HashMap<Pair<String, String>, ReplyTurnEntity>()
        val replyContextParts = mutableListOf<ReplyContextPartEntity>()
        @Volatile var onBeforeUpdateCas: ((ConversationEntity) -> Unit)? = null

        private data class Snapshot(
            val conversations: Map<String, ConversationEntity>,
            val nodes: Map<String, List<MessageNodeEntity>>,
            val receipts: Map<String, OperationReceiptEntity>,
            val chatSendInputs: Map<String, ChatSendInputEntity>,
            val tails: Map<Pair<String, String>, ReplyTailEntity>,
            val choices: Map<Triple<String, String, String>, ReplyChoiceEntity>,
            val members: Map<Pair<String, String>, ReplyTailNodeEntity>,
            val turns: Map<Pair<String, String>, ReplyTurnEntity>,
            val contextParts: List<ReplyContextPartEntity>,
        )

        private fun takeSnapshot() = synchronized(this) {
            Snapshot(
                conversations = LinkedHashMap(conversationsFlow.value),
                nodes = nodeRows.mapValues { (_, list) -> list.toList() },
                receipts = LinkedHashMap(receipts),
                chatSendInputs = LinkedHashMap(chatSendInputs),
                tails = LinkedHashMap(replyTails),
                choices = LinkedHashMap(replyChoices),
                members = LinkedHashMap(replyMembers),
                turns = LinkedHashMap(replyTurns),
                contextParts = replyContextParts.toList(),
            )
        }

        private fun restoreSnapshot(snap: Snapshot) = synchronized(this) {
            conversationsFlow.value = snap.conversations
            nodeRows.clear()
            snap.nodes.forEach { (k, v) -> nodeRows[k] = v.toMutableList() }
            receipts.clear()
            receipts.putAll(snap.receipts)
            chatSendInputs.clear()
            chatSendInputs.putAll(snap.chatSendInputs)
            replyTails.clear()
            replyTails.putAll(snap.tails)
            replyChoices.clear()
            replyChoices.putAll(snap.choices)
            replyMembers.clear()
            replyMembers.putAll(snap.members)
            replyTurns.clear()
            replyTurns.putAll(snap.turns)
            replyContextParts.clear()
            replyContextParts.addAll(snap.contextParts)
        }

        private fun activeNodesLocked(convId: String): List<MessageNodeEntity> {
            val hidden = replyMembers.keys.filter { it.first == convId }.mapTo(HashSet()) { it.second }
            return nodeRows[convId].orEmpty().filter { it.id !in hidden }.sortedBy { it.nodeIndex }
        }

        private fun keyedNodesLocked(convId: String, activeOnly: Boolean): List<MessageNodeDAO.KeyedMessageNode> {
            val source = if (activeOnly) activeNodesLocked(convId) else nodeRows[convId].orEmpty().sortedBy { it.nodeIndex }
            return source.map { entity ->
                MessageNodeDAO.KeyedMessageNode(
                    key = MessageNodeDAO.NodeCursorKey(
                        nodeIndex = entity.nodeIndex.toLong(),
                        rowId = nodeRowIds.getOrPut(entity.id) { ++nextNodeRowId },
                    ),
                    entity = entity,
                )
            }.sortedWith(compareBy({ it.key.nodeIndex }, { it.key.rowId }))
        }

        private fun ConversationEntity.toLight() = LightConversationEntity(
            id = id, assistantId = assistantId, title = title, isPinned = isPinned,
            createAt = createAt, updateAt = updateAt, folderId = folderId, characterId = characterId,
            revision = revision, generation = generation,
        )

        val conversationDao: ConversationDAO = Proxy.newProxyInstance(
            ConversationDAO::class.java.classLoader,
            arrayOf(ConversationDAO::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getConversationById" -> synchronized(this) {
                    val id = args!![0] as String
                    conversationsFlow.value[id]?.takeIf { it.deletedAt == null }?.copy()?.also { item ->
                        item.hasReplyTails = replyTails.keys.any { it.first == id } || replyMembers.keys.any { it.first == id }
                        item.hasInputs = chatSendInputs.values.any { it.conversationId == id }
                    }
                }
                "getConversationByIdIncludingDeleted" -> synchronized(this) {
                    val id = args!![0] as String
                    conversationsFlow.value[id]?.copy()?.also { item ->
                        item.hasReplyTails = replyTails.keys.any { it.first == id } || replyMembers.keys.any { it.first == id }
                        item.hasInputs = chatSendInputs.values.any { it.conversationId == id }
                    }
                }
                "conversationRow" -> synchronized(this) {
                    val id = args!![0] as String
                    val includeDeleted = args[1] as Boolean
                    val entity = conversationsFlow.value[id]?.takeIf { includeDeleted || it.deletedAt == null }
                        ?: return@synchronized null
                    ConversationDAO.ConversationRow(
                        item = entity,
                        cliBytes = entity.cliSession.toByteArray().size,
                        hasReplyTails = replyTails.keys.any { it.first == id },
                        hasInputs = chatSendInputs.values.any { it.conversationId == id },
                    )
                }
                "existsById" -> synchronized(this) {
                    conversationsFlow.value[args!![0] as String]?.deletedAt == null && args[0] in conversationsFlow.value
                }
                "existsByIdIncludingDeleted" -> synchronized(this) {
                    (args!![0] as String) in conversationsFlow.value
                }
                "insert", "upsert" -> synchronized(this) {
                    val entity = args!![0] as ConversationEntity
                    conversationsFlow.value = conversationsFlow.value + (entity.id to entity)
                    Unit
                }
                "update" -> synchronized(this) {
                    val entity = args!![0] as ConversationEntity
                    conversationsFlow.value = conversationsFlow.value + (entity.id to entity)
                    Unit
                }
                "updateCas" -> {
                    val id = args!![0] as String
                    val currentBefore = synchronized(this) { conversationsFlow.value[id] }
                    if (currentBefore != null) onBeforeUpdateCas?.invoke(currentBefore)
                    synchronized(this) {
                        val expectedRev = args[1] as Long
                        val expectedGen = args[2] as Long
                        val expectedEpoch = if (args.size > 22 && args[22] is Long) args[22] as Long else 0L
                        val newEpoch = if (args.size > 23 && args[23] is Long) args[23] as Long else expectedEpoch
                        val wsSel = if (args.size > 24) args[24] as String? else null
                        val current = conversationsFlow.value[id]
                        if (current == null || current.deletedAt != null ||
                            current.revision != expectedRev || current.generation != expectedGen ||
                            current.replyEpoch != expectedEpoch
                        ) {
                            0
                        } else {
                            val updated = current.copy(
                                assistantId = args[3] as String,
                                title = args[4] as String,
                                nodes = args[5] as String,
                                createAt = args[6] as Long,
                                updateAt = args[7] as Long,
                                chatSuggestions = args[8] as String,
                                isPinned = args[9] as Boolean,
                                customSystemPrompt = args[10] as String,
                                modeInjectionIds = args[11] as String,
                                lorebookIds = args[12] as String,
                                diceIds = args[13] as String,
                                workspaceCwd = args[14] as String,
                                workspaceCwdScoped = args[15] as Boolean,
                                folderId = args[16] as String,
                                tavernMetadata = args[17] as String,
                                characterId = args[18] as String,
                                cliSession = args[19] as String,
                                compression = args[20] as String,
                                collaborationOverride = args[21] as String?,
                                replyEpoch = newEpoch,
                                workspaceSelection = wsSel,
                                revision = current.revision + 1,
                            )
                            conversationsFlow.value = conversationsFlow.value + (id to updated)
                            1
                        }
                    }
                }
                "updateTitle" -> synchronized(this) {
                    val id = args!![0] as String
                    val title = args[1] as String
                    conversationsFlow.value[id]?.let { cur ->
                        conversationsFlow.value = conversationsFlow.value + (id to cur.copy(title = title, revision = cur.revision + 1))
                    }
                    Unit
                }
                "updateChatSuggestions" -> synchronized(this) {
                    val id = args!![0] as String
                    val suggestions = args[1] as String
                    conversationsFlow.value[id]?.let { cur ->
                        conversationsFlow.value = conversationsFlow.value + (id to cur.copy(chatSuggestions = suggestions))
                    }
                    Unit
                }
                "updateCliSessionIfCurrent" -> synchronized(this) {
                    val id = args!![0] as String
                    val cli = args[1] as String
                    val rev = args[2] as Long
                    val gen = args[3] as Long
                    val cur = conversationsFlow.value[id]
                    if (cur != null && cur.deletedAt == null && cur.revision == rev && cur.generation == gen) {
                        conversationsFlow.value = conversationsFlow.value + (id to cur.copy(cliSession = cli, revision = cur.revision + 1))
                        1
                    } else 0
                }
                "delete" -> synchronized(this) {
                    val entity = args!![0] as ConversationEntity
                    conversationsFlow.value = conversationsFlow.value - entity.id
                    nodeRows.remove(entity.id)
                    Unit
                }
                "getAllIds" -> synchronized(this) {
                    conversationsFlow.value.values.filter { it.deletedAt == null }.map { it.id }
                }
                "getConversationsOfAssistant" -> {
                    val asstId = args!![0] as String
                    conversationsFlow.map { map ->
                        map.values.filter { it.assistantId == asstId && it.deletedAt == null }.map { it.toLight() }
                    }
                }
                "getPinnedConversations" -> conversationsFlow.map { map ->
                    map.values.filter { it.isPinned && it.deletedAt == null }.map { it.toLight() }
                }
                "observeConversationInvalidationRows" -> {
                    val asstId = args!![0] as String
                    conversationsFlow.map { map ->
                        map.values.filter { it.assistantId == asstId && it.deletedAt == null }
                            .map { ConversationInvalidationRow(it.id, it.updateAt, it.folderId) }
                    }
                }
                "getLightConversationsByIds" -> synchronized(this) {
                    @Suppress("UNCHECKED_CAST")
                    val ids = (args!![0] as List<String>).toSet()
                    conversationsFlow.value.values.filter { it.id in ids && it.deletedAt == null }.map { it.toLight() }
                }
                "hasCompanionInbox" -> false
                "pendingAgyChats" -> emptyList<String>()
                "latestNonEmptyConversationId" -> null
                "getTitlesOfAssistant" -> emptyList<String>()
                else -> defaultProxyReturn(method)
            }
        } as ConversationDAO

        val messageNodeDao: MessageNodeDAO = Proxy.newProxyInstance(
            MessageNodeDAO::class.java.classLoader,
            arrayOf(MessageNodeDAO::class.java),
        ) { _, method, args ->
            when (method.name) {
                "insertAll", "upsertChangedNodes" -> synchronized(this) {
                    @Suppress("UNCHECKED_CAST")
                    val incoming = args!![0] as List<MessageNodeEntity>
                    for (entity in incoming) {
                        nodeRowIds.getOrPut(entity.id) { ++nextNodeRowId }
                        val list = nodeRows.getOrPut(entity.conversationId) { mutableListOf() }
                        val idx = list.indexOfFirst { it.id == entity.id }
                        if (idx >= 0) list[idx] = entity else list.add(entity)
                    }
                    Unit
                }
                "deleteByConversation" -> synchronized(this) {
                    nodeRows.remove(args!![0] as String)
                    Unit
                }
                "deleteByIds" -> synchronized(this) {
                    val convId = args!![0] as String
                    @Suppress("UNCHECKED_CAST")
                    val ids = (args[1] as List<String>).toSet()
                    nodeRows[convId]?.removeAll { it.id in ids }
                    Unit
                }
                "updateSelectIndex" -> synchronized(this) {
                    val convId = args!![0] as String
                    val nodeId = args[1] as String
                    val selectIdx = args[2] as Int
                    nodeRows[convId]?.let { list ->
                        val idx = list.indexOfFirst { it.id == nodeId }
                        if (idx >= 0) list[idx] = list[idx].copy(selectIndex = selectIdx)
                    }
                    Unit
                }
                "updatePositionAndSelection" -> synchronized(this) {
                    val convId = args!![0] as String
                    val nodeId = args[1] as String
                    val nodeIdx = args[2] as Int
                    val selectIdx = args[3] as Int
                    nodeRows[convId]?.let { list ->
                        val idx = list.indexOfFirst { it.id == nodeId }
                        if (idx >= 0) list[idx] = list[idx].copy(nodeIndex = nodeIdx, selectIndex = selectIdx)
                    }
                    Unit
                }
                "getNodesOfConversationPaged" -> synchronized(this) {
                    keyedNodesLocked(args!![0] as String, activeOnly = true)
                        .map { it.entity }.drop(args[2] as Int).take(args[1] as Int)
                }
                "getOriginalNodesPaged" -> synchronized(this) {
                    keyedNodesLocked(args!![0] as String, activeOnly = false)
                        .map { it.entity }.drop(args[2] as Int).take(args[1] as Int)
                }
                "getActiveNodesFirstPage" -> synchronized(this) {
                    keyedNodesLocked(args!![0] as String, activeOnly = true).take(args[1] as Int)
                }
                "getOriginalNodesFirstPage" -> synchronized(this) {
                    keyedNodesLocked(args!![0] as String, activeOnly = false).take(args[1] as Int)
                }
                "getActiveNodesAfter" -> synchronized(this) {
                    val lastIdx = args!![1] as Long
                    val lastRowId = args[2] as Long
                    keyedNodesLocked(args[0] as String, activeOnly = true)
                        .filter { it.key.nodeIndex > lastIdx || (it.key.nodeIndex == lastIdx && it.key.rowId > lastRowId) }
                        .take(args[3] as Int)
                }
                "getOriginalNodesAfter" -> synchronized(this) {
                    val lastIdx = args!![1] as Long
                    val lastRowId = args[2] as Long
                    keyedNodesLocked(args[0] as String, activeOnly = false)
                        .filter { it.key.nodeIndex > lastIdx || (it.key.nodeIndex == lastIdx && it.key.rowId > lastRowId) }
                        .take(args[3] as Int)
                }
                "getActiveNodeKeysFirstPage" -> synchronized(this) {
                    keyedNodesLocked(args!![0] as String, activeOnly = true).take(args[1] as Int).map { it.key }
                }
                "getOriginalNodeKeysFirstPage" -> synchronized(this) {
                    keyedNodesLocked(args!![0] as String, activeOnly = false).take(args[1] as Int).map { it.key }
                }
                "getActiveNodeKeysAfter" -> synchronized(this) {
                    val lastIdx = args!![1] as Long
                    val lastRowId = args[2] as Long
                    keyedNodesLocked(args[0] as String, activeOnly = true)
                        .filter { it.key.nodeIndex > lastIdx || (it.key.nodeIndex == lastIdx && it.key.rowId > lastRowId) }
                        .take(args[3] as Int).map { it.key }
                }
                "getOriginalNodeKeysAfter" -> synchronized(this) {
                    val lastIdx = args!![1] as Long
                    val lastRowId = args[2] as Long
                    keyedNodesLocked(args[0] as String, activeOnly = false)
                        .filter { it.key.nodeIndex > lastIdx || (it.key.nodeIndex == lastIdx && it.key.rowId > lastRowId) }
                        .take(args[3] as Int).map { it.key }
                }
                "getActiveNodeByKey" -> synchronized(this) {
                    keyedNodesLocked(args!![0] as String, activeOnly = true)
                        .firstOrNull { it.key.nodeIndex == args[1] as Long && it.key.rowId == args[2] as Long }
                }
                "getOriginalNodeByKey" -> synchronized(this) {
                    keyedNodesLocked(args!![0] as String, activeOnly = false)
                        .firstOrNull { it.key.nodeIndex == args[1] as Long && it.key.rowId == args[2] as Long }
                }
                "countActiveNodes" -> synchronized(this) {
                    keyedNodesLocked(args!![0] as String, activeOnly = true).size
                }
                "countOriginalNodes" -> synchronized(this) {
                    keyedNodesLocked(args!![0] as String, activeOnly = false).size
                }
                "getNodeIdsOfConversationPaged" -> synchronized(this) {
                    activeNodesLocked(args!![0] as String).drop(args[2] as Int).take(args[1] as Int).map { it.id }
                }
                "getOriginalNodeIdsPaged" -> synchronized(this) {
                    nodeRows[args!![0] as String].orEmpty().sortedBy { it.nodeIndex }
                        .drop(args[2] as Int).take(args[1] as Int).map { it.id }
                }
                "getNodeById" -> synchronized(this) {
                    val convId = args!![0] as String
                    val nodeId = args[1] as String
                    activeNodesLocked(convId).firstOrNull { it.id == nodeId }
                }
                "getOriginalNodeById" -> synchronized(this) {
                    val convId = args!![0] as String
                    val nodeId = args[1] as String
                    nodeRows[convId]?.firstOrNull { it.id == nodeId }
                }
                "getExistingNodeIds" -> synchronized(this) {
                    val convId = args!![0] as String
                    @Suppress("UNCHECKED_CAST")
                    val ids = (args[1] as List<String>).toSet()
                    nodeRows[convId].orEmpty().map { it.id }.filter { it in ids }
                }
                "hasFileReference", "hasRawFileReference" -> false
                "getSubagentReferencingMessages", "findNodesContaining", "findOriginalNodesContaining" -> emptyList<Any>()
                // ReplyTailDAO methods
                "tails" -> synchronized(this) {
                    val convId = args!![0] as String
                    replyTails.values.filter { it.conversationId == convId }
                }
                "tail" -> synchronized(this) {
                    replyTails[(args!![0] as String) to (args[1] as String)]
                }
                "expiredTails" -> emptyList<ReplyTailEntity>()
                "upsertTail" -> synchronized(this) {
                    val t = args!![0] as ReplyTailEntity
                    replyTails[t.conversationId to t.tailId] = t
                    Unit
                }
                "deleteTail" -> synchronized(this) {
                    if (replyTails.remove((args!![0] as String) to (args[1] as String)) != null) 1 else 0
                }
                "choices" -> synchronized(this) {
                    val convId = args!![0] as String
                    replyChoices.values.filter { it.conversationId == convId }
                }
                "choice" -> synchronized(this) {
                    replyChoices[Triple(args!![0] as String, args[1] as String, args[2] as String)]
                }
                "upsertChoices" -> synchronized(this) {
                    @Suppress("UNCHECKED_CAST")
                    val list = args!![0] as List<ReplyChoiceEntity>
                    list.forEach { replyChoices[Triple(it.conversationId, it.anchorNodeId, it.answerId)] = it }
                    Unit
                }
                "deleteChoice" -> synchronized(this) {
                    if (replyChoices.remove(Triple(args!![0] as String, args[1] as String, args[2] as String)) != null) 1 else 0
                }
                "members" -> synchronized(this) {
                    val convId = args!![0] as String
                    replyMembers.values.filter { it.conversationId == convId }
                }
                "tailMembers" -> synchronized(this) {
                    val convId = args!![0] as String
                    val tailId = args[1] as String
                    replyMembers.values.filter { it.conversationId == convId && it.tailId == tailId }
                }
                "membership" -> synchronized(this) {
                    replyMembers[(args!![0] as String) to (args[1] as String)]
                }
                "insertMembers" -> synchronized(this) {
                    @Suppress("UNCHECKED_CAST")
                    val list = args!![0] as List<ReplyTailNodeEntity>
                    list.forEach { replyMembers[it.conversationId to it.nodeId] = it }
                    Unit
                }
                "deleteMembers" -> synchronized(this) {
                    val convId = args!![0] as String
                    val tailId = args[1] as String
                    val keys = replyMembers.entries.filter { it.value.conversationId == convId && it.value.tailId == tailId }.map { it.key }
                    keys.forEach { replyMembers.remove(it) }
                    keys.size
                }
                "insertTurn" -> synchronized(this) {
                    val turn = args!![0] as ReplyTurnEntity
                    replyTurns[turn.conversationId to turn.operationId] = turn
                    Unit
                }
                "updateTurn" -> synchronized(this) {
                    val turn = args!![0] as ReplyTurnEntity
                    val key = turn.conversationId to turn.operationId
                    if (key in replyTurns) {
                        replyTurns[key] = turn
                        1
                    } else 0
                }
                "turn" -> synchronized(this) {
                    replyTurns[(args!![0] as String) to (args[1] as String)]
                }
                "turnsForReply" -> synchronized(this) {
                    val convId = args!![0] as String
                    val replyId = args[1] as String
                    replyTurns.values.filter { it.conversationId == convId && it.replyId == replyId }
                }
                "clearTurns" -> synchronized(this) {
                    val convId = args!![0] as String
                    val keys = replyTurns.keys.filter { it.first == convId }
                    keys.forEach { replyTurns.remove(it) }
                    keys.size
                }
                "contextKeys" -> emptyList<ReplyTailDAO.ContextKey>()
                "deleteContext" -> 0
                "insertContextPart" -> synchronized(this) {
                    replyContextParts += args!![0] as ReplyContextPartEntity
                    Unit
                }
                "contextParts" -> emptyList<String>()
                "putContext" -> Unit
                "readContext" -> null
                else -> defaultProxyReturn(method)
            }
        } as MessageNodeDAO

        private fun emptyCursor(exists: Boolean = false): Cursor {
            var moved = false
            return Proxy.newProxyInstance(
                Cursor::class.java.classLoader,
                arrayOf(Cursor::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "moveToFirst" -> { moved = true; exists }
                    "moveToNext" -> if (!moved && exists) { moved = true; true } else false
                    "getInt" -> 1
                    "getLong" -> 1L
                    "getString" -> ""
                    "isNull" -> true
                    "close" -> Unit
                    else -> null
                }
            } as Cursor
        }

        private val noopStmt: SupportSQLiteStatement = Proxy.newProxyInstance(
            SupportSQLiteStatement::class.java.classLoader,
            arrayOf(SupportSQLiteStatement::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "executeInsert" -> 1L
                "executeUpdateDelete" -> 1
                else -> Unit
            }
        } as SupportSQLiteStatement

        private val sqliteDb: SupportSQLiteDatabase = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            when (method.name) {
                "isOpen" -> true
                "inTransaction" -> currentTxFrame().depth > 0
                "compileStatement" -> noopStmt
                "query" -> {
                    val sql = args?.firstOrNull()?.toString().orEmpty()
                    emptyCursor(exists = sql.contains("sqlite_master"))
                }
                "execSQL" -> Unit
                else -> null
            }
        } as SupportSQLiteDatabase

        private val helper = object : SupportSQLiteOpenHelper {
            override val databaseName: String = "in-memory-chat"
            override fun setWriteAheadLoggingEnabled(enabled: Boolean) = Unit
            override val writableDatabase: SupportSQLiteDatabase = sqliteDb
            override val readableDatabase: SupportSQLiteDatabase = sqliteDb
            override fun close() = Unit
        }

        private class TxFrame {
            var depth = 0
            var succeeded = false
            var snapshot: Snapshot? = null
        }

        private val txFrame = ThreadLocal.withInitial { TxFrame() }

        private fun defaultProxyReturn(method: java.lang.reflect.Method): Any? {
            if (method.returnType == Flow::class.java) return flowOf(emptyList<Any>())
            if (method.returnType == java.lang.Boolean.TYPE) return false
            if (method.returnType == java.lang.Integer.TYPE) return 0
            if (method.returnType == java.lang.Long.TYPE) return 0L
            if (method.returnType == List::class.java) return emptyList<Any>()
            val name = method.name
            return when {
                name.startsWith("has") || name.startsWith("exists") || name.startsWith("is") -> false
                name.startsWith("count") -> 0
                name.startsWith("delete") || name.startsWith("purge") || name.startsWith("expire") -> 0
                name.startsWith("get") && (name.endsWith("s") || name.contains("Ids") || name.contains("All") || name.contains("Of")) -> emptyList<Any>()
                name.startsWith("list") || name.startsWith("find") || name.startsWith("owned") || name == "unfinished" || name == "active" -> emptyList<Any>()
                name.startsWith("insert") || name.startsWith("upsert") || name.startsWith("clear") -> Unit
                else -> null
            }
        }

        val favoriteDao: FavoriteDAO = Proxy.newProxyInstance(
            FavoriteDAO::class.java.classLoader,
            arrayOf(FavoriteDAO::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getFavoriteNodeIdsOfConversation" -> emptyList<String>()
                "deleteByRefKeys", "deleteOrphanNodeFavorites" -> 0
                else -> defaultProxyReturn(method)
            }
        } as FavoriteDAO

        val receiptDao: OperationReceiptDAO = Proxy.newProxyInstance(
            OperationReceiptDAO::class.java.classLoader,
            arrayOf(OperationReceiptDAO::class.java),
        ) { _, method, args ->
            when (method.name) {
                "upsert", "insert" -> synchronized(this) {
                    val r = args!![0] as OperationReceiptEntity
                    receipts[r.operationId] = r
                    Unit
                }
                "advanceReceipt" -> synchronized(this) {
                    val opId = args!![0] as String
                    val expectedPhase = args[1] as String
                    val expectedAfter = args[2] as String
                    val phase = args[3] as String
                    val after = args[4] as String
                    val now = args[5] as Long
                    val cur = receipts[opId]
                    if (cur != null && cur.phase == expectedPhase && cur.afterToken == expectedAfter) {
                        receipts[opId] = cur.copy(phase = phase, afterToken = after, updatedAt = now)
                        1
                    } else 0
                }
                "get" -> synchronized(this) { receipts[args!![0] as String] }
                "enqueue" -> synchronized(this) {
                    val input = args!![0] as ChatSendInputEntity
                    val pos = if (input.position == 0L) ++nextChatSendPos else input.position
                    chatSendInputs[input.operationId] = input.copy(position = pos)
                    Unit
                }
                "inputTarget" -> synchronized(this) { chatSendInputs[args!![0] as String]?.target }
                "updateInputTarget" -> synchronized(this) {
                    val key = args!![0] as String
                    val target = args[1] as String
                    val cur = chatSendInputs[key] ?: return@synchronized 0
                    chatSendInputs[key] = cur.copy(target = target)
                    1
                }
                "replaceInput" -> synchronized(this) {
                    val key = args!![0] as String
                    val target = args[1] as String
                    val parts = args[2] as String
                    val uploads = args[3] as String
                    val cur = chatSendInputs[key]?.takeIf { it.parts.isNotEmpty() } ?: return@synchronized 0
                    chatSendInputs[key] = cur.copy(target = target, parts = parts, uploads = uploads)
                    1
                }
                "attachInput" -> synchronized(this) {
                    val key = args!![0] as String
                    val target = args[1] as String
                    val cur = chatSendInputs[key] ?: return@synchronized 0
                    chatSendInputs[key] = cur.copy(target = target, parts = "", uploads = "")
                    1
                }
                "updateAttachedInputTarget" -> synchronized(this) {
                    val key = args!![0] as String
                    val target = args[1] as String
                    val cur = chatSendInputs[key]?.takeIf { it.parts.isEmpty() } ?: return@synchronized 0
                    chatSendInputs[key] = cur.copy(target = target)
                    1
                }
                "hasAttachedInput" -> synchronized(this) {
                    chatSendInputs[args!![0] as String]?.parts == ""
                }
                "removeInput" -> synchronized(this) {
                    chatSendInputs.remove(args!![0] as String)
                    Unit
                }
                "clearInputs" -> synchronized(this) {
                    val convId = args!![0] as String
                    chatSendInputs.entries.removeIf { it.value.conversationId == convId }
                    Unit
                }
                "pendingChats" -> synchronized(this) {
                    chatSendInputs.values.sortedBy { it.position }.map { it.conversationId }.distinct()
                }
                "inputs" -> synchronized(this) {
                    val convId = args!![0] as String
                    chatSendInputs.values
                        .filter { it.conversationId == convId }
                        .sortedBy { it.position }
                        .mapNotNull { input ->
                            val r = receipts[input.operationId] ?: return@mapNotNull null
                            OperationReceiptDAO.Input(
                                operationId = input.operationId,
                                target = input.target,
                                phase = r.phase,
                                bytes = input.parts.toByteArray().size,
                            )
                        }
                }
                "attachedInputs" -> synchronized(this) {
                    val convId = args!![0] as String
                    chatSendInputs.values
                        .filter { it.conversationId == convId && it.parts.isEmpty() }
                        .sortedBy { it.position }
                        .mapNotNull { input ->
                            val r = receipts[input.operationId] ?: return@mapNotNull null
                            OperationReceiptDAO.Input(
                                operationId = input.operationId,
                                target = input.target,
                                phase = r.phase,
                                bytes = 0,
                            )
                        }
                }
                "readInput" -> synchronized(this) {
                    val key = args!![0] as String
                    val offset = args[1] as Int
                    val length = args[2] as Int
                    val bytes = chatSendInputs[key]?.parts?.toByteArray() ?: ByteArray(0)
                    bytes.copyOfRange(offset, (offset + length).coerceAtMost(bytes.size))
                }
                "inputReferences" -> synchronized(this) {
                    val needle = args!![0] as String
                    chatSendInputs.values.any { needle in it.parts }
                }
                "inputUploads" -> synchronized(this) {
                    chatSendInputs.values.map { it.uploads }.filter { it.isNotEmpty() }
                }
                "inputUploadsForChat" -> synchronized(this) {
                    val convId = args!![0] as String
                    chatSendInputs.values.filter { it.conversationId == convId && it.uploads.isNotEmpty() }.map { it.uploads }
                }
                "matchesSendPath" -> synchronized(this) {
                    val convId = args!![0] as String
                    val gen = args[1] as Long
                    val assistant = args[2] as String
                    val epoch = args[3] as Long
                    val c = conversationsFlow.value[convId]
                    c != null && c.deletedAt == null && c.generation == gen && c.assistantId == assistant && c.replyEpoch == epoch
                }
                "hasInputs" -> synchronized(this) {
                    val convId = args!![0] as String
                    chatSendInputs.values.any { it.conversationId == convId }
                }
                "hasPendingBusyInputs" -> synchronized(this) {
                    val convId = args!![0] as String
                    chatSendInputs.values.any { input ->
                        if (input.conversationId != convId) return@any false
                        val phase = receipts[input.operationId]?.phase ?: return@any false
                        input.parts.isNotEmpty() || phase == "ATTACHED" || phase == "WRITING"
                    }
                }
                "hasQueuedInputs" -> synchronized(this) {
                    val convId = args!![0] as String
                    chatSendInputs.values.any { it.conversationId == convId && it.parts.isNotEmpty() }
                }
                "hasUnconfirmedSend" -> synchronized(this) {
                    val owner = args!![0] as String
                    receipts.values.any { it.objectKey == owner && it.domain == "CHAT_SEND" && it.phase == "UNCONFIRMED" }
                }
                "advanceInput" -> synchronized(this) {
                    val key = args!![0] as String
                    @Suppress("UNCHECKED_CAST")
                    val from = args[1] as List<String>
                    val phase = args[2] as String
                    val now = args[3] as Long
                    val cur = receipts[key]
                    if (cur != null && cur.phase in from) {
                        receipts[key] = cur.copy(phase = phase, updatedAt = now)
                        1
                    } else 0
                }
                "advanceInputWithToken" -> synchronized(this) {
                    val key = args!![0] as String
                    val fromPhase = args[1] as String
                    val expectedBefore = args[2] as String
                    val newPhase = args[3] as String
                    val newBefore = args[4] as String
                    val now = args[5] as Long
                    val cur = receipts[key]
                    if (cur != null && cur.phase == fromPhase && cur.beforeToken == expectedBefore) {
                        receipts[key] = cur.copy(phase = newPhase, beforeToken = newBefore, afterToken = "", updatedAt = now)
                        1
                    } else 0
                }
                "holdInputs" -> synchronized(this) {
                    val owner = args!![0] as String
                    val now = args[1] as Long
                    val holdable = setOf("QUEUED", "HELD", "EDITING", "PREPARING")
                    receipts.replaceAll { k, v ->
                        if (v.objectKey == owner && k.startsWith("chat-send:") && v.phase in holdable) {
                            v.copy(phase = "HELD", updatedAt = now)
                        } else v
                    }
                    Unit
                }
                "suspendInputs" -> synchronized(this) {
                    val owner = args!![0] as String
                    val phase = args[1] as String
                    val now = args[2] as Long
                    val suspendable = setOf("QUEUED", "HELD", "EDITING", "PREPARING", "ATTACHED")
                    receipts.replaceAll { k, v ->
                        if (v.objectKey == owner && k.startsWith("chat-send:") && v.phase in suspendable) {
                            v.copy(phase = phase, updatedAt = now)
                        } else v
                    }
                    Unit
                }
                "finishJoinedRequests" -> synchronized(this) {
                    val chat = args!![0] as String
                    val owner = args[1] as String
                    val phase = args[2] as String
                    val result = args[3] as String
                    val now = args[4] as Long
                    receipts.replaceAll { _, v ->
                        if (v.objectKey == chat && v.phase == "JOINED" && v.afterToken == owner) {
                            v.copy(phase = phase, afterToken = result, updatedAt = now)
                        } else v
                    }
                    Unit
                }
                "advanceDomainPhase" -> synchronized(this) {
                    val opId = args!![0] as String
                    val expectedPhase = args[1] as String
                    val phase = args[2] as String
                    val after = args[3] as String
                    val err = args[4] as String
                    val now = args[5] as Long
                    val cur = receipts[opId]
                    if (cur != null && cur.phase == expectedPhase) {
                        receipts[opId] = cur.copy(phase = phase, afterToken = after, errorCode = err, updatedAt = now)
                        1
                    } else 0
                }
                "updateAfterTokenCas" -> synchronized(this) {
                    val opId = args!![0] as String
                    val expectedPhase = args[1] as String
                    val expectedAfter = args[2] as String
                    val after = args[3] as String
                    val now = args[4] as Long
                    val cur = receipts[opId]
                    if (cur != null && cur.phase == expectedPhase && cur.afterToken == expectedAfter) {
                        receipts[opId] = cur.copy(afterToken = after, updatedAt = now)
                        1
                    } else 0
                }
                "delete" -> synchronized(this) {
                    if (receipts.remove(args!![0] as String) != null) 1 else 0
                }
                "deleteByIds" -> synchronized(this) {
                    @Suppress("UNCHECKED_CAST")
                    val ids = args!![0] as List<String>
                    var n = 0
                    ids.forEach { if (receipts.remove(it) != null) n++ }
                    n
                }
                "listByObject" -> synchronized(this) {
                    val key = args!![0] as String
                    receipts.values.filter { it.objectKey == key }
                }
                "listByDomain" -> synchronized(this) {
                    val domain = args!![0] as String
                    receipts.values.filter { it.domain == domain }
                }
                "listByDomainAndObject" -> synchronized(this) {
                    val domain = args!![0] as String
                    val key = args[1] as String
                    receipts.values.filter { it.domain == domain && it.objectKey == key }
                }
                "listByDomainAndPhases" -> synchronized(this) {
                    val domain = args!![0] as String
                    @Suppress("UNCHECKED_CAST")
                    val phases = args[1] as List<String>
                    receipts.values.filter { it.domain == domain && it.phase in phases }
                }
                "pendingSearchIndexes", "queuedAgyRequests", "openOperationIds", "expiredMessageDeletions" -> emptyList<Any>()
                else -> defaultProxyReturn(method)
            }
        } as OperationReceiptDAO

        private fun currentTxFrame(): TxFrame = checkNotNull(txFrame.get())

        val database: AppDatabase = object : AppDatabase() {
            override val transactionExecutor: Executor get() = txPool

            @Suppress("OVERRIDE_DEPRECATION")
            override fun beginTransaction() {
                val frame = currentTxFrame()
                if (frame.depth == 0) {
                    frame.succeeded = false
                    frame.snapshot = takeSnapshot()
                }
                frame.depth++
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun setTransactionSuccessful() {
                val frame = currentTxFrame()
                if (frame.depth == 1) frame.succeeded = true
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun endTransaction() {
                val frame = currentTxFrame()
                frame.depth--
                if (frame.depth == 0) {
                    val snap = frame.snapshot
                    frame.snapshot = null
                    if (!frame.succeeded && snap != null) restoreSnapshot(snap)
                }
            }

            override fun inTransaction(): Boolean = currentTxFrame().depth > 0
            override val isOpen: Boolean get() = true
            override fun clearAllTables() = Unit
            override fun createInvalidationTracker(): InvalidationTracker =
                InvalidationTracker(this, emptyMap(), emptyMap(), "conversationentity")
            override val openHelper: SupportSQLiteOpenHelper = helper
            override fun conversationDao(): ConversationDAO = conversationDao
            override fun messageNodeDao(): MessageNodeDAO = messageNodeDao
            override fun favoriteDao(): FavoriteDAO = favoriteDao
            override fun operationReceiptDao(): OperationReceiptDAO = receiptDao
            override fun attachmentRetentionDao(): AttachmentRetentionDAO = Proxy.newProxyInstance(
                AttachmentRetentionDAO::class.java.classLoader,
                arrayOf(AttachmentRetentionDAO::class.java),
            ) { _, method, _ -> defaultProxyReturn(method) } as AttachmentRetentionDAO
            override fun workDao(): WorkDAO = Proxy.newProxyInstance(
                WorkDAO::class.java.classLoader,
                arrayOf(WorkDAO::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "ownedVersions", "unfinished" -> emptyList<Any>()
                    "deleteTasks", "clearReferences" -> Unit
                    else -> defaultProxyReturn(method)
                }
            } as WorkDAO
            override fun managedFileDao(): ManagedFileDAO = Proxy.newProxyInstance(
                ManagedFileDAO::class.java.classLoader,
                arrayOf(ManagedFileDAO::class.java),
            ) { _, method, _ -> defaultProxyReturn(method) } as ManagedFileDAO
            override fun memoryDao() = FakeMemoryDAO()
            override fun memoryConsolidationDao() = error("unused")
            override fun genMediaDao() = error("unused")
            override fun noteDao(): NoteDAO = Proxy.newProxyInstance(
                NoteDAO::class.java.classLoader,
                arrayOf(NoteDAO::class.java),
            ) { _, method, _ -> defaultProxyReturn(method) } as NoteDAO
            override fun workspaceDao() = error("unused")
            override fun workspaceDeviceMountDao() = error("unused")
            override fun workspaceRemoteConfigDao() = error("unused")
            override fun workspaceSandboxConfigDao() = error("unused")
            override fun subagentPresetLibraryDao() = error("unused")
            override fun folderDao(): FolderDAO = Proxy.newProxyInstance(
                FolderDAO::class.java.classLoader,
                arrayOf(FolderDAO::class.java),
            ) { _, method, _ -> defaultProxyReturn(method) } as FolderDAO
            override fun translationHistoryDao() = error("unused")
            override fun mediaCreationDao() = error("unused")
            override fun characterDao() = error("unused")
            override fun usageRecordDao() = error("unused")
            override fun lanSyncDao() = error("unused")
            override fun boardDao(): BoardDAO = me.rerere.rikkihub.data.board.InMemoryBoardDAO()
            override fun codexDialogDao() = error("unused")
            override fun boardStewardDao() = error("unused")
            override fun distillDao() = error("unused")
        }

        fun close() {
            txPool.shutdownNow()
        }
    }

    private val mainDispatcherInstalled = AtomicBoolean(false)

    init {
        if (mainRefCount.getAndIncrement() == 0) {
            Dispatchers.setMain(Dispatchers.Default)
        }
        mainDispatcherInstalled.set(true)
    }

    companion object {
        private val mainRefCount = AtomicInteger(0)
    }

    val app: Application = FakeApp(rootDir)
    val appScope = AppScope()
    val settingsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val appEventBus = AppEventBus()
    val db = InMemoryDb()
    val usageDao = UsageTestDAO()
    val usageRecorder = UsageRecorder(usageDao, appScope)
    val stewardDao = InMemoryBoardStewardDAO()

    private val dataStore = PreferenceDataStoreFactory.create(
        scope = settingsScope,
        produceFile = { File(rootDir, "settings.preferences_pb") },
    )
    private val mutationRuntime = MutationRuntime(
        rootDir = File(rootDir, "mutation"),
        restoreMarkerFile = File(rootDir, "mutation/restore.marker"),
    )
    val settingsStore = SettingsStore.forTesting(
        dataStore = dataStore,
        runtime = mutationRuntime,
        scope = settingsScope,
    )

    private val wsRow = WorkspaceEntity(
        id = "ws-local",
        name = "Local",
        root = "ws-local",
        shellStatus = WorkspaceShellStatus.READY.name,
        createdAt = 1L,
        updatedAt = 1L,
        backendKind = me.rerere.workspace.ssh.WorkspaceBackendKind.LOCAL,
    )
    private val wsMap = ConcurrentHashMap<String, WorkspaceEntity>().apply { put(wsRow.id, wsRow) }
    private val wsDao = object : WorkspaceDAO {
        override fun listFlow() = flowOf(wsMap.values.toList())
        override suspend fun getById(id: String) = wsMap[id]
        override suspend fun insert(workspace: WorkspaceEntity) { wsMap[workspace.id] = workspace }
        override suspend fun getAll() = wsMap.values.toList()
        override suspend fun updateName(id: String, name: String, updatedAt: Long) = 0
        override suspend fun updateSubagentModelId(id: String, modelId: String?, updatedAt: Long) = 0
        override suspend fun updateSubagentAllowContext(id: String, allowContext: Boolean, updatedAt: Long) = 0
        override suspend fun updateSubagentPresetsJson(id: String, json: String, updatedAt: Long) = 0
        override suspend fun updateExposeUpload(id: String, exposed: Boolean, updatedAt: Long) = 0
        override suspend fun updateExposeSkills(id: String, exposed: Boolean, updatedAt: Long) = 0
        override suspend fun updateExposeToolOutputs(id: String, exposed: Boolean, updatedAt: Long) = 0
        override suspend fun updateToolApprovalsJson(id: String, json: String, updatedAt: Long) = 0
        override suspend fun updateToolEnablementJson(id: String, json: String, updatedAt: Long) = 0
        override suspend fun updateLastAccessAt(id: String, lastAccessAt: Long?, updatedAt: Long) = 0
        override suspend fun touchUpdatedAt(id: String, updatedAt: Long) = 1
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long) = 0
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long) = 0
        override suspend fun setFirstMessageFileSnapshot(id: String, enabled: Boolean, updatedAt: Long) = 0
        override suspend fun setFirstMessageFileSnapshotDepth(id: String, depth: Int, updatedAt: Long) = 0
        override suspend fun setBackendKind(id: String, backendKind: me.rerere.workspace.ssh.WorkspaceBackendKind, updatedAt: Long) = 1
        override suspend fun setFreehand(id: String, enabled: Boolean, updatedAt: Long) = 0
        override suspend fun setCodemodeMode(id: String, mode: String, updatedAt: Long) = 0
        override suspend fun setCodemodeApproval(id: String, approval: String, updatedAt: Long) = 0
        override suspend fun updateLinuxRuntimeId(id: String, runtimeId: String?, updatedAt: Long) = 0
        override suspend fun updateShellStatusForIds(ids: List<String>, shellStatus: String, updatedAt: Long) = 0
        override suspend fun deleteById(id: String) = 0
    }

    private val spawnedSubprocesses = mutableListOf<ScriptedAcpSubprocess>()
    private val baseManager = WorkspaceManager(File(rootDir, "ws-base"))
    private val localBackend = LocalWorkspaceBackend(baseManager, RootfsInstaller(baseManager), File(rootDir, "ws-tmp"), null)
    private val proxyBackend: WorkspaceBackend = Proxy.newProxyInstance(
        WorkspaceBackend::class.java.classLoader,
        arrayOf(WorkspaceBackend::class.java),
    ) { _, method, args ->
        when (method.name) {
            "openSubprocess" -> {
                val handler = acpPromptHandler ?: error("No acpPromptHandler configured")
                ScriptedAcpSubprocess(handler).also { synchronized(spawnedSubprocesses) { spawnedSubprocesses += it } }
            }
            else -> method.invoke(localBackend, *(args ?: emptyArray()))
        }
    } as WorkspaceBackend

    val workspaceRepository = WorkspaceRepository(
        dao = wsDao,
        manager = proxyBackend,
        settingsStore = settingsStore,
        runtimeGate = WorkspaceRuntimeGate(joinTimeoutMillis = 2_000L),
    )
    private val acpSessionManager = AcpSessionManager(
        context = app,
        workspaceRepository = workspaceRepository,
        history = CliHistory(File(rootDir, "antihistory")),
        catalogStore = CliCatalogStore(File(rootDir, CliCatalogStore.FILE_NAME)),
    )
    private val agyRuntime = AntigravityCliRuntime(
        context = app,
        settings = settingsStore,
        workspaces = workspaceRepository,
        manager = acpSessionManager,
        scope = appScope,
    )

    private val filesManager = FilesManager(
        context = app,
        repository = FilesRepository(db.database.managedFileDao()),
        appScope = appScope,
        retentionDao = db.database.attachmentRetentionDao(),
    )
    val repo = ConversationRepository(
        conversationDAO = db.conversationDao,
        messageNodeDAO = db.messageNodeDao,
        favoriteDAO = db.favoriteDao,
        database = db.database,
        filesManager = filesManager,
        messageFtsManager = MessageFtsManager(db.database),
        noBackupDir = File(rootDir, "repo-nobackup").apply { mkdirs() },
    )
    private val memoryRepository = MemoryRepository(FakeMemoryDAO())
    private val okHttpClient = OkHttpClient()
    val providerManager = ProviderManager(
        client = okHttpClient,
        cacheDir = File(rootDir, "provider_cache").apply { mkdirs() },
        identityDir = File(rootDir, "provider_identity").apply { mkdirs() },
    )
    val generationLoop = GenerationLoop(
        context = app,
        providerManager = providerManager,
        json = JsonInstant,
        usageRecorder = usageRecorder,
    ).apply {
        statusStrings = StatusStringResolver { id, args -> "status:$id:${args.joinToString(",")}" }
    }
    private val tavernRuntime = TavernRuntime()
    private val mcpManager = McpManager(settingsStore, appScope, filesManager, okHttpClient)
    private val skillManager = SkillManager(
        filesRoot = File(rootDir, "skills").apply { mkdirs() },
        ensureBuiltins = { File(rootDir, "skills/builtins").apply { mkdirs() } },
        pruneEnabled = {},
    )
    private val localTools = LocalTools(app, appEventBus, TTSManager(app, okHttpClient), settingsStore)
    private val chatToolFactory = ChatToolFactory(
        memoryRepository = memoryRepository,
        conversationRepository = repo,
        localTools = localTools,
        mcpManager = mcpManager,
        skillManager = skillManager,
        workspaceRepository = workspaceRepository,
        context = app,
        settingsStore = settingsStore,
        generationLoop = generationLoop,
        qubagu = Qubagu(tavernRuntime.regexFactory),
        filesManager = filesManager,
    )
    private val memoryScheduler = MemoryConsolidationScheduler(
        scope = appScope,
        worker = object : MemoryConsolidationWorker {
            override suspend fun consolidate(
                memoryId: String,
                conversationIds: Set<Uuid>,
                fullReview: Boolean,
            ): me.rerere.rikkihub.data.ai.MemoryConsolidationRun? = null
            override suspend fun pendingOf(conversation: Conversation): me.rerere.rikkihub.data.ai.PendingMemoryConversation? = null
            override suspend fun memoryIdsWithUpdates(): List<String> = emptyList()
            override suspend fun findPending(memoryId: String): List<me.rerere.rikkihub.data.ai.PendingMemoryConversation> = emptyList()
            override suspend fun markConsolidated(conversation: Conversation) = Unit
        },
    )
    private val boardRepository = BoardRepository(db.database.boardDao(), File(rootDir, "boards").apply { mkdirs() })
    private val pebbleEngine = PebbleEngine.Builder()
        .loader(AssistantTemplateLoader(settingsStore = settingsStore))
        .defaultLocale(Locale.getDefault())
        .autoEscaping(false)
        .build()

    lateinit var model: Model
        private set
    lateinit var agyProviderSetting: ProviderSetting.AntigravityCli
        private set
    lateinit var assistant: Assistant
        private set
    var boardSteward: CompanionEngine? = null
        private set
    lateinit var chatService: ChatService
        private set

    suspend fun start() {
        if (customAgyProvider != null) {
            model = Model(
                modelId = "agy-test-model",
                displayName = "AGY Test Model",
                abilities = listOf(ModelAbility.TOOL),
                contextLength = 128_000,
            )
            agyProviderSetting = ProviderSetting.AntigravityCli(
                id = ProviderSetting.AntigravityCli.ID,
                models = listOf(model),
                hostId = "local",
                sourceRevision = "rev-test-1",
            )
            providerManager.registerProvider("antigravity_cli", customAgyProvider)
        } else {
            val linuxRoot = checkNotNull(workspaceRepository.localLinuxDir("ws-local"))
            File(linuxRoot, "usr/bin/agy").apply {
                parentFile!!.mkdirs()
                writeText("stub")
            }
            settingsStore.settingsSnapshot()
            settingsStore.update { current ->
                current.copy(
                    providers = current.providers.map {
                        if (it is ProviderSetting.AntigravityCli) it.copy(hostId = "ws-local") else it
                    },
                )
            }
            val discovered = agyRuntime.ensureCatalogIfNeeded()
            agyProviderSetting = discovered
            model = discovered.models.first().copy(contextLength = 128_000)
            agyProviderSetting = discovered.copy(models = listOf(model) + discovered.models.drop(1))
            providerManager.registerProvider("antigravity_cli", AntigravityCliProvider(agyRuntime))
        }

        val effectiveCollab = collaboration ?: if (autoContinue) {
            CollaborationConfig(autoContinue = true)
        } else null
        assistant = Assistant(
            name = "AGY Full Chain Assistant",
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
            localTools = localToolOptions,
            collaboration = effectiveCollab,
        )
        settingsStore.update { current ->
            val others = current.providers.filterNot { it is ProviderSetting.AntigravityCli }
            current.copy(
                providers = others + agyProviderSetting,
                assistants = listOf(assistant),
                assistantId = assistant.id,
                chatModelId = model.id,
                enableAutoTitle = false,
                enableSuggestion = false,
                networkSetting = NetworkSetting(enableAutoRetry = false),
            )
        }
        withTimeout(10_000L) {
            settingsStore.settingsFlow.first { s ->
                !s.init &&
                    s.assistantId == assistant.id &&
                    s.chatModelId == model.id &&
                    s.assistants.any { it.id == assistant.id } &&
                    s.providers.any { it is ProviderSetting.AntigravityCli && it.models.any { m -> m.id == model.id } }
            }
        }
        val mainChatRef = AtomicReference<((Uuid) -> Conversation?)>()
        if (enableBoardSteward) {
            val templates = BoardTemplates(app)
            boardSteward = CompanionEngine(
                filesDir = File(rootDir, "steward").apply { mkdirs() },
                settingsStore = settingsStore,
                dao = stewardDao,
                boards = boardRepository,
                generationLoop = generationLoop,
                worker = BoardWorker({ "" }, settingsStore, boardRepository, templates, BoardAgent(generationLoop)),
                templates = templates,
                appScope = appScope,
                mainChat = { id -> mainChatRef.get()?.invoke(id) },
            )
        }
        chatService = ChatService(
            context = app,
            appScope = appScope,
            appEventBus = appEventBus,
            settingsStore = settingsStore,
            conversationRepo = repo,
            memoryRepository = memoryRepository,
            memoryConsolidationScheduler = memoryScheduler,
            generationLoop = generationLoop,
            translationHandler = TranslationHandler(providerManager = providerManager),
            templateTransformer = TemplateTransformer(engine = pebbleEngine, settingsStore = settingsStore),
            providerManager = providerManager,
            chatToolFactory = chatToolFactory,
            mcpManager = mcpManager,
            filesManager = filesManager,
            workspaceRepository = workspaceRepository,
            folderRepository = FolderRepository(db.database.folderDao(), db.conversationDao),
            claudeLifeManager = ClaudeLifeManager(appScope, settingsStore, providerManager, usageRecorder),
            tavernRuntime = tavernRuntime,
            usageRecorder = usageRecorder,
            skillManager = skillManager,
            noteRepository = NoteRepository(db.database.noteDao(), appScope),
            boardRepository = boardRepository,
            boardSteward = boardSteward,
        )
        mainChatRef.set { id -> chatService.getConversationFlow(id).value }
    }

    suspend fun createAndOpenConversation(
        nodes: List<MessageNode> = emptyList(),
        title: String = "Test Chat",
    ): Conversation {
        val conv = Conversation(
            id = Uuid.random(),
            assistantId = assistant.id,
            title = title,
            messageNodes = nodes,
        )
        repo.insertConversation(conv)
        chatService.addConversationReference(conv.id)
        chatService.initializeConversation(conv.id)
        return checkNotNull(repo.getConversationById(conv.id))
    }

    suspend fun awaitIdle(conversationId: Uuid, timeoutMs: Long = 20_000L) {
        withTimeout(timeoutMs) {
            chatService.getGenerationJobStateFlow(conversationId).first { it == null }
        }
    }

    suspend fun awaitCondition(description: String, timeoutMs: Long = 15_000L, predicate: suspend () -> Boolean) {
        val ok = withTimeoutOrNull(timeoutMs) {
            while (!predicate()) delay(20L)
            true
        }
        if (ok != true) {
            val errs = chatService.errors.value.joinToString("; ") { e ->
                "${e.title}: ${e.error} (${e.error.stackTraceToString().lineSequence().take(6).joinToString(" | ")})"
            }
            val convSummary = db.conversationsFlow.value.keys.joinToString(", ") { id ->
                val nodes = db.nodeRows[id]?.size ?: 0
                "$id(nodes=$nodes)"
            }
            assertTrue("Timed out waiting for: $description | errors=[$errs] | db=[$convSummary]", false)
        }
    }

    fun close() {
        runCatching { chatService.cleanup() }
        synchronized(spawnedSubprocesses) {
            spawnedSubprocesses.forEach { runCatching { it.close() } }
            spawnedSubprocesses.clear()
        }
        appScope.cancel()
        settingsScope.cancel()
        db.close()
        if (mainDispatcherInstalled.compareAndSet(true, false)) {
            if (mainRefCount.decrementAndGet() == 0) {
                runCatching { Dispatchers.resetMain() }
            }
        }
    }
}

class AntigravityCliFullChainDeliveryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun scriptedProvider(
        steps: List<suspend (AgyProviderAttempt?, String, List<UIMessage>, TextGenerationParams, (StreamChunk) -> Unit) -> Unit>,
    ): Provider<ProviderSetting.AntigravityCli> {
        val queue = ArrayDeque(steps)
        return object : Provider<ProviderSetting.AntigravityCli> {
            override suspend fun listModels(providerSetting: ProviderSetting.AntigravityCli): List<Model> =
                providerSetting.models

            override suspend fun generateText(
                providerSetting: ProviderSetting.AntigravityCli,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): TextGenerationResult = error("Unexpected generateText on managed AGY path")

            override suspend fun streamText(
                providerSetting: ProviderSetting.AntigravityCli,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): Flow<StreamChunk> = channelFlowDeliveringFailure<StreamChunk> {
                val attempt = currentCoroutineContext()[AgyProviderAttempt]
                val reqId = attempt?.beginRequest() ?: Uuid.random().toHexString()
                val step = synchronized(queue) { queue.removeFirstOrNull() }
                    ?: error("No scripted step remaining")
                step(attempt, reqId, messages, params) { chunk ->
                    attempt?.pending?.offered(chunk)
                    trySend(chunk)
                }
            }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)
        }
    }

    private fun cliInput(attempt: String, call: String = "initial", bytes: Long = 100L) = UIMessage.CliInput(
        attempt = attempt,
        messageId = null,
        part = 0,
        kind = "text",
        sha256 = "sha-$attempt-$call",
        totalBytes = bytes,
        retainedBytes = bytes,
        call = call,
    )

    private fun cliNotice(attempt: String, kind: String = "checkpoint") = UIMessage.CliNotice(
        attempt = attempt,
        prompt = 0,
        kind = kind,
    )

    // ---- P1-14 (JVM Full-Chain Production Delivery Tests) ----

    @Test
    fun `fullChain A to Reset to B content safety exhaustion preserves both versions with A selectable and single usage`() =
        runBlocking {
            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("fullchain-safety"),
                streamOutput = true,
                acpPromptHandler = { handle ->
                    handle.sendText("step-1", "Version A full answer")
                    handle.sendUsage(inputTokens = 100, outputTokens = 5)
                    handle.sendText("step-2", "\n\nVersion B before safety")
                    handle.sendUsage(inputTokens = 100, outputTokens = 12)
                    handle.sendText("step-3", "\n\n$AGY_CONTENT_SAFETY_ERROR")
                    handle.sendResult("end_turn")
                },
            )
            try {
                harness.start()
                val conv = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv.id, listOf(UIMessagePart.Text("Tell me a story")))
                harness.awaitCondition("generation started and completed") {
                    harness.chatService.getGenerationJobStateFlow(conv.id).first() == null &&
                        (harness.repo.getConversationById(conv.id)?.messageNodes?.size ?: 0) >= 2
                }
                val persisted = checkNotNull(harness.repo.getConversationById(conv.id))
                assertEquals(2, persisted.messageNodes.size)
                val assistantNode = persisted.messageNodes[1]
                assertEquals("Both A and B must be preserved in the same node", 2, assistantNode.messages.size)
                val msgA = assistantNode.messages[0]
                val msgB = assistantNode.messages[1]
                assertEquals("Version A full answer", msgA.toText())
                assertEquals(MessageStopReason.INCOMPLETE, msgA.stopReason)
                assertEquals("Version B before safety", msgB.toText())
                assertEquals(MessageStopReason.CONTENT_FILTER, msgB.stopReason)
                assertEquals("uncertain", msgB.cliHistoryStatus)
                assertEquals(1, assistantNode.selectIndex)

                // A must remain selectable via real selectMessageNode.
                harness.chatService.selectMessageNode(conv.id, assistantNode.id, selectIndex = 0)
                val afterSelect = checkNotNull(harness.repo.getConversationById(conv.id))
                assertEquals(0, afterSelect.messageNodes[1].selectIndex)
                assertEquals(msgA.id, afterSelect.messageNodes[1].currentMessage.id)

                // UsageRecorder recorded usage accurately once.
                harness.awaitCondition("usage record persisted") { harness.usageDao.records.isNotEmpty() }
                val rec = harness.usageDao.records.single()
                assertEquals(100L, rec.promptTokens)
                assertEquals(12L, rec.completionTokens)
            } finally {
                harness.close()
            }
        }

    @Test
    fun `fullChain non-streaming A to B with user stop drains Pending tail retains B and reconciles finalUsage`() =
        runBlocking {
            val aCheckpointed = CompletableDeferred<Unit>()
            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("fullchain-nonstream-stop"),
                streamOutput = false,
                acpPromptHandler = { handle ->
                    handle.sendText("step-1", "Non-stream version A")
                    handle.sendUsage(inputTokens = 100, outputTokens = 5)
                    handle.sendText("step-2", "\n\nNon-stream version B head")
                    // Wait until A is checkpointed on disk, then wait for user cancel.
                    runBlocking {
                        aCheckpointed.await()
                        handle.cancelReceived.await()
                    }
                    // Final usage correction right before cancel terminates prompt.
                    handle.sendUsage(inputTokens = 100, outputTokens = 9)
                    handle.sendResult("cancelled")
                },
            )
            try {
                harness.start()
                val conv = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv.id, listOf(UIMessagePart.Text("Generate non-streaming")))
                harness.awaitCondition("version A checkpointed on disk") {
                    val saved = harness.repo.getConversationById(conv.id)
                    saved?.messageNodes?.getOrNull(1)?.messages?.any { it.toText() == "Non-stream version A" } == true
                }
                aCheckpointed.complete(Unit)
                // Give B head frame a moment to arrive into Pending before stopping.
                delay(120L)
                harness.chatService.markGenerationStopped(conv.id)
                harness.chatService.stopGeneration(conv.id)
                harness.awaitIdle(conv.id)
                val sendReceipts = harness.db.receipts.values.filter { it.domain == "CHAT_SEND" }
                assertTrue("Expected CHAT_SEND receipt, got $sendReceipts", sendReceipts.isNotEmpty())
                assertEquals("Post-write stop receipt must be UNCONFIRMED, got $sendReceipts", "UNCONFIRMED", sendReceipts.single().phase)

                val persisted = checkNotNull(harness.repo.getConversationById(conv.id))
                val assistantNode = persisted.messageNodes[1]
                assertEquals("Both A and stopped B must be persisted", 2, assistantNode.messages.size)
                val msgA = assistantNode.messages[0]
                val msgB = assistantNode.messages[1]
                assertEquals("Non-stream version A", msgA.toText())
                assertNull("Old A must be unfrozen once B replaces it", msgA.stopped)
                assertEquals(MessageStopReason.INCOMPLETE, msgA.stopReason)
                assertEquals("Non-stream version B head", msgB.toText())
                assertNotNull("Stopped B must be frozen on final save", msgB.stopped)
                assertEquals(1, assistantNode.selectIndex)
                assertEquals(100, msgB.usage?.promptTokens)
                assertEquals(9, msgB.usage?.completionTokens)
                assertEquals(100, msgB.lastUsage?.promptTokens)
                assertEquals(9, msgB.lastUsage?.completionTokens)
                assertEquals(false, msgB.usageComplete)

                harness.awaitCondition("usage recorded once") { harness.usageDao.records.isNotEmpty() }
                val rec = harness.usageDao.records.single()
                assertEquals(100L, rec.promptTokens)
                assertEquals(9L, rec.completionTokens)
            } finally {
                harness.close()
            }
        }

    @Test
    fun `fullChain split think tag after A rolls back provisional preview slot leaving A selected with zero B slot`() =
        runBlocking {
            val openAngleSeen = CompletableDeferred<Unit>()
            val releaseThinkRest = CompletableDeferred<Unit>()
            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("fullchain-split-think"),
                streamOutput = true,
                acpPromptHandler = { handle ->
                    handle.sendText("step-1", "Visible answer A")
                    handle.sendText("step-2", "\n\n<")
                    runBlocking {
                        openAngleSeen.await()
                        releaseThinkRest.await()
                    }
                    handle.sendText("step-2", "think>hidden secret reasoning</think>")
                    handle.sendResult("end_turn")
                },
            )
            try {
                harness.start()
                val conv = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv.id, listOf(UIMessagePart.Text("Explain quietly")))
                harness.awaitCondition("provisional '<' slot opened in memory") {
                    val live = harness.chatService.getConversationFlow(conv.id).value
                    val node = live.messageNodes.getOrNull(1)
                    node != null && node.messages.size == 2 && node.currentMessage.toText() == "<"
                }
                openAngleSeen.complete(Unit)
                releaseThinkRest.complete(Unit)
                harness.awaitIdle(conv.id)

                val liveAfter = harness.chatService.getConversationFlow(conv.id).value
                val persisted = checkNotNull(harness.repo.getConversationById(conv.id))
                for ((label, state) in listOf("live" to liveAfter, "persisted" to persisted)) {
                    val node = state.messageNodes[1]
                    assertEquals("$label: B must not occupy a slot", 1, node.messages.size)
                    assertEquals("$label: A must stay selected", 0, node.selectIndex)
                    assertEquals("$label: A body intact", "Visible answer A", node.currentMessage.toText())
                    assertEquals("$label: A remains INCOMPLETE", MessageStopReason.INCOMPLETE, node.currentMessage.stopReason)
                }
            } finally {
                harness.close()
            }
        }

    // ---- P0-3 Additional Phases (SETTLED / FAILED pure thinking + rollback then real text recovery) ----

    @Test
    fun `P0-3 pure think tag at SETTLED and FAILED never steals slot from A and rollback recovers when real text follows`() =
        runBlocking {
            val openSeen = CompletableDeferred<Unit>()
            val thinkRolledBack = CompletableDeferred<Unit>()
            val provider = scriptedProvider(
                listOf(
                    // Turn 1: A -> Reset -> pure <think> at SETTLED (non-streaming / single chunk)
                    { attempt, reqId, _, _, send ->
                        attempt?.writing()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "Settled A"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", "<think>secret at settled</think>"))
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Finish("end_turn", reqId, "agy-test-model"))
                    },
                    // Turn 2: A -> Reset -> pure <think> at FAILED
                    { attempt, _, _, _, send ->
                        attempt?.writing()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "Failed A"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", "<think>secret at failed</think>"))
                        throw CliContentSafetyException()
                    },
                    // Turn 3: A -> Reset -> '<' -> 'think>secret</think>' (rolls back!) -> 'Real B' (re-enters slot!)
                    { attempt, reqId, _, _, send ->
                        attempt?.writing()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "Recovery A"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", "<"))
                        openSeen.await()
                        send(StreamChunk.TextDelta("2", "think>hidden</think>"))
                        thinkRolledBack.await()
                        send(StreamChunk.TextDelta("2", "Real B body"))
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Finish("end_turn", reqId, "agy-test-model"))
                    },
                )
            )
            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("p0-3-phases"),
                streamOutput = true,
                customAgyProvider = provider,
            )
            try {
                harness.start()
                // Turn 1
                val conv1 = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv1.id, listOf(UIMessagePart.Text("q1")))
                harness.awaitCondition("turn 1 done") {
                    harness.chatService.getGenerationJobStateFlow(conv1.id).first() == null &&
                        (harness.repo.getConversationById(conv1.id)?.messageNodes?.size ?: 0) >= 2
                }
                val n1 = checkNotNull(harness.repo.getConversationById(conv1.id)).messageNodes[1]
                assertEquals(1, n1.messages.size)
                assertEquals("Settled A", n1.currentMessage.toText())
                assertEquals(MessageStopReason.INCOMPLETE, n1.currentMessage.stopReason)

                // Turn 2
                val conv2 = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv2.id, listOf(UIMessagePart.Text("q2")))
                harness.awaitCondition("turn 2 done") {
                    harness.chatService.getGenerationJobStateFlow(conv2.id).first() == null &&
                        (harness.repo.getConversationById(conv2.id)?.messageNodes?.size ?: 0) >= 2
                }
                val n2 = checkNotNull(harness.repo.getConversationById(conv2.id)).messageNodes[1]
                assertEquals(1, n2.messages.size)
                assertEquals("Failed A", n2.currentMessage.toText())
                assertEquals(MessageStopReason.CONTENT_FILTER, n2.currentMessage.stopReason)

                // Turn 3
                val conv3 = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv3.id, listOf(UIMessagePart.Text("q3")))
                harness.awaitCondition("turn 3 provisional '<' opened") {
                    val node = harness.chatService.getConversationFlow(conv3.id).value.messageNodes.getOrNull(1)
                    node != null && node.messages.size == 2 && node.currentMessage.toText() == "<"
                }
                openSeen.complete(Unit)
                harness.awaitCondition("turn 3 rolled back to A") {
                    val node = harness.chatService.getConversationFlow(conv3.id).value.messageNodes.getOrNull(1)
                    node != null && node.messages.size == 1 && node.currentMessage.toText() == "Recovery A"
                }
                thinkRolledBack.complete(Unit)
                harness.awaitIdle(conv3.id)
                val n3 = checkNotNull(harness.repo.getConversationById(conv3.id)).messageNodes[1]
                assertEquals(2, n3.messages.size)
                assertEquals("Recovery A", n3.messages[0].toText())
                assertEquals("Real B body", n3.messages[1].parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text })
                assertNull(n3.messages[1].stopReason)
                assertEquals(1, n3.selectIndex)
            } finally {
                harness.close()
            }
        }

    // ---- P1-1 Auto-Continuation Failure Preserves MAX_TOKENS ----

    @Test
    fun `P1-1 managed AGY max_tokens followed by failed auto-continuation preserves original body and MAX_TOKENS`() =
        runBlocking {
            val stepCount = AtomicInteger(0)
            val originalDraftText = "This is a sufficiently long draft text that stops cleanly at the output limit boundary."
            val provider = scriptedProvider(
                listOf(
                    // Step 1: explicit max_tokens triggers auto-continuation
                    { attempt, reqId, _, _, send ->
                        stepCount.incrementAndGet()
                        attempt?.writing()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", originalDraftText))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Usage(UsageUpdate(promptTokens = 100, completionTokens = 50, totalTokens = 150)))
                        send(StreamChunk.Finish("max_tokens", reqId, "agy-test-model"))
                    },
                    // Step 2: auto-continuation emits partial unverified suffix then fails with content safety
                    { attempt, _, _, _, send ->
                        stepCount.incrementAndGet()
                        attempt?.writing()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "unverified continuation suffix"))
                        throw CliContentSafetyException()
                    },
                )
            )
            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("p1-1-autocont"),
                streamOutput = true,
                autoContinue = true,
                customAgyProvider = provider,
            )
            try {
                harness.start()
                val conv = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv.id, listOf(UIMessagePart.Text("Write a long essay")))
                harness.awaitCondition("both steps executed and job idle") {
                    stepCount.get() == 2 && harness.chatService.getGenerationJobStateFlow(conv.id).first() == null
                }
                val persisted = checkNotNull(harness.repo.getConversationById(conv.id))
                val assistantNode = persisted.messageNodes[1]
                assertEquals(1, assistantNode.messages.size)
                assertEquals(originalDraftText, assistantNode.currentMessage.toText())
                assertEquals(
                    "Persisted draft must preserve MAX_TOKENS (never null)",
                    MessageStopReason.MAX_TOKENS,
                    assistantNode.currentMessage.stopReason,
                )
            } finally {
                harness.close()
            }
        }

    // ---- P1-2 Mandatory Terminal Conflict Throws + Closed Strictly Bound to Original Node ----

    @Test
    fun `P1-2 selection drift before mandatory SETTLED throws conflict without StepFinished and Closed ignores moved node`() =
        runBlocking {
            val previewReady = CompletableDeferred<Unit>()
            val allowSettled = CompletableDeferred<Unit>()
            val closedAllowed = CompletableDeferred<Unit>()
            val provider = scriptedProvider(
                listOf(
                    // Test (a): Selection drifts externally before mandatory SETTLED
                    { attempt, reqId, _, _, send ->
                        attempt?.writing()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "Draft before drift"))
                        previewReady.await()
                        allowSettled.await()
                        send(StreamChunk.TextDelta("1", " more"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Finish("end_turn", reqId, "agy-test-model"))
                    },
                )
            )
            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("p1-2-conflict"),
                streamOutput = true,
                customAgyProvider = provider,
            )
            try {
                harness.start()
                val conv = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv.id, listOf(UIMessagePart.Text("hello")))
                harness.awaitCondition("preview published on disk") {
                    harness.repo.getConversationById(conv.id)?.messageNodes?.size == 2
                }
                val foreign = UIMessage.assistant("Foreign sibling")
                harness.chatService.restoreConfigurationConversation(conv.id) { current ->
                    val node = current.messageNodes[1]
                    current.copy(
                        messageNodes = listOf(
                            current.messageNodes[0],
                            node.copy(messages = node.messages + foreign, selectIndex = 1),
                        )
                    )
                }
                previewReady.complete(Unit)
                allowSettled.complete(Unit)
                harness.awaitIdle(conv.id)

                val errors = harness.chatService.errors.value.filter { it.conversationId == conv.id }
                assertTrue(
                    "Mandatory SETTLED drift must surface MutationConflictException, got $errors",
                    errors.any { it.error is MutationConflictException },
                )
                // Foreign selection was NOT overwritten by the drifted SETTLED frame.
                assertEquals(foreign.id, harness.chatService.getConversationFlow(conv.id).value.messageNodes[1].currentMessage.id)

                // Test (b): Move published message to a DIFFERENT node before Closed runs -> Closed must NOT mutate it!
                val msgPublished = CompletableDeferred<Unit>()
                val provider2 = scriptedProvider(
                    listOf(
                        { attempt, reqId, _, _, send ->
                            attempt?.writing()
                            send(StreamChunk.TextStart("1"))
                            send(StreamChunk.TextDelta("1", "Bound body"))
                            send(StreamChunk.TextEnd("1"))
                            msgPublished.complete(Unit)
                            closedAllowed.await()
                            attempt?.input = listOf(cliInput(reqId, call = "initial", bytes = 77))
                            attempt?.cliNotices = listOf(cliNotice(reqId, kind = "compacted"))
                            throw CliContentSafetyException()
                        },
                    )
                )
                val harness2 = RealChatServiceTestHarness(
                    rootDir = tempFolder.newFolder("p1-2-closed-bound"),
                    streamOutput = true,
                    customAgyProvider = provider2,
                )
                try {
                    harness2.start()
                    val conv2 = harness2.createAndOpenConversation()
                    harness2.chatService.sendMessage(conv2.id, listOf(UIMessagePart.Text("hi")))
                    msgPublished.await()
                    harness2.awaitCondition("Bound body checkpointed") {
                        harness2.repo.getConversationById(conv2.id)?.messageNodes?.getOrNull(1)
                            ?.currentMessage?.toText() == "Bound body"
                    }
                    // Move the message to a brand-new node ID (deleting the originally bound nodeId).
                    val movedNodeId = Uuid.random()
                    harness2.chatService.restoreConfigurationConversation(conv2.id) { cur ->
                        val origNode = cur.messageNodes[1]
                        val movedNode = MessageNode(id = movedNodeId, messages = origNode.messages, selectIndex = 0)
                        cur.copy(messageNodes = listOf(cur.messageNodes[0], movedNode))
                    }
                    closedAllowed.complete(Unit)
                    harness2.awaitIdle(conv2.id)

                    val movedMsgAfter = harness2.chatService.getConversationFlow(conv2.id).value
                        .messageNodes.first { it.id == movedNodeId }.currentMessage
                    assertTrue("Closed must not mutate message moved to another node", movedMsgAfter.cliInput.isEmpty())
                    assertTrue("Closed must not attach notices to moved node", movedMsgAfter.cliNotices.isEmpty())
                    assertNotEquals(MessageStopReason.CONTENT_FILTER, movedMsgAfter.stopReason)
                } finally {
                    harness2.close()
                }
            } finally {
                harness.close()
            }
        }

    // ---- P1-3 FAILED Racing with markStopped Unifies Under CANCELLED Freeze ----

    @Test
    fun `P1-3 FAILED racing with markStopped while waiting on persistenceMutex stays frozen and never regresses`() =
        runBlocking {
            val previewPersisted = CompletableDeferred<Unit>()
            val lockHeldForRace = CompletableDeferred<Unit>()
            val releaseLockForFailed = CompletableDeferred<Unit>()
            val failedEntered = CompletableDeferred<Unit>()
            val provider = scriptedProvider(
                listOf(
                    { attempt, _, _, _, send ->
                        attempt?.writing()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "Before stop race"))
                        previewPersisted.await()
                        lockHeldForRace.await()
                        send(StreamChunk.TextDelta("1", " plus tail"))
                        failedEntered.complete(Unit)
                        throw CliContentSafetyException()
                    },
                )
            )
            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("p1-3-stop-race"),
                streamOutput = true,
                customAgyProvider = provider,
            )
            try {
                harness.start()
                val conv = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv.id, listOf(UIMessagePart.Text("race me")))
                harness.awaitCondition("initial preview persisted") {
                    harness.repo.getConversationById(conv.id)?.messageNodes?.getOrNull(1)
                        ?.currentMessage?.toText() == "Before stop race"
                }
                // Pause the next DB update (which belongs to a concurrent metadata restore holding persistenceMutex)
                // so FAILED callback blocks waiting on persistenceMutex while markGenerationStopped executes!
                val holderInDb = CompletableDeferred<Unit>()
                harness.db.onBeforeUpdateCas = {
                    if (holderInDb.complete(Unit)) {
                        runBlocking { releaseLockForFailed.await() }
                    }
                }
                val holderJob = launch(Dispatchers.IO) {
                    harness.chatService.restoreConfigurationConversation(conv.id) { it.copy(title = "Held") }
                }
                withTimeout(15_000L) { holderInDb.await() }
                previewPersisted.complete(Unit)
                lockHeldForRace.complete(Unit)
                withTimeout(15_000L) { failedEntered.await() }
                // Give FAILED callback a moment to enter NonCancellable and block on persistenceMutex.
                delay(80L)
                // Now user stops concurrently while FAILED is blocked waiting on persistenceMutex!
                val stopJob = launch(Dispatchers.IO) {
                    harness.chatService.markGenerationStopped(conv.id)
                }
                // Wait briefly for markStopped to run inside synchronized(session) before releasing persistenceMutex.
                delay(80L)
                // Release persistenceMutex so FAILED runs under the lock after markStopped!
                harness.db.onBeforeUpdateCas = null
                releaseLockForFailed.complete(Unit)
                withTimeout(15_000L) {
                    holderJob.join()
                    stopJob.join()
                }
                harness.awaitIdle(conv.id)

                val persisted = checkNotNull(harness.repo.getConversationById(conv.id))
                val msg = persisted.messageNodes[1].currentMessage
                assertNotNull("Message must remain frozen (stopped != null) after FAILED races with markStopped", msg.stopped)
                assertEquals("Before stop race plus tail", msg.toText())
                assertEquals(
                    "User-stopped message must not be overwritten by business failure stopReason",
                    MessageStopReason.INCOMPLETE,
                    msg.stopReason,
                )
            } finally {
                harness.close()
            }
        }

    // ---- P1-4 Concurrent Config Restore Preserves Provisional INCOMPLETE + Active ReplyPlan Guard ----

    @Test
    fun `P1-4 concurrent config restore preserves provisional B INCOMPLETE on disk and ReplyPlan rejects structural writes`() =
        runBlocking {
            val bProvisionalReady = CompletableDeferred<Unit>()
            val finishB = CompletableDeferred<Unit>()
            val provider = scriptedProvider(
                listOf(
                    // Run 1: stream provisional B, pause while config restore persists
                    { attempt, reqId, _, _, send ->
                        attempt?.writing()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "Version A"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", "Provisional B"))
                        bProvisionalReady.await()
                        finishB.await()
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Finish("end_turn", reqId, "agy-test-model"))
                    },
                    // Run 2: historical ReplyPlan regenerate paused in-flight
                    { attempt, reqId, _, _, send ->
                        attempt?.writing()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "Historical candidate"))
                        awaitCancellation()
                    },
                )
            )
            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("p1-4-projection"),
                streamOutput = true,
                customAgyProvider = provider,
            )
            try {
                harness.start()
                val conv = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv.id, listOf(UIMessagePart.Text("q1")))
                harness.awaitCondition("provisional B checkpointed on disk") {
                    val saved = harness.repo.getConversationById(conv.id)
                    saved?.messageNodes?.getOrNull(1)?.messages?.size == 2
                }
                // Verify memory has B stopReason == null, disk has B stopReason == INCOMPLETE
                assertNull(harness.chatService.getConversationFlow(conv.id).value.messageNodes[1].messages[1].stopReason)
                assertEquals(
                    MessageStopReason.INCOMPLETE,
                    harness.repo.getConversationById(conv.id)!!.messageNodes[1].messages[1].stopReason,
                )

                // Concurrent restoreConfigurationConversation while provisional B is in-flight!
                harness.chatService.restoreConfigurationConversation(conv.id) { it.copy(title = "Restored During B") }
                val afterRestoreDisk = checkNotNull(harness.repo.getConversationById(conv.id))
                assertEquals("Restored During B", afterRestoreDisk.title)
                assertEquals(
                    "Concurrent config restore must preserve provisional B INCOMPLETE on disk",
                    MessageStopReason.INCOMPLETE,
                    afterRestoreDisk.messageNodes[1].messages[1].stopReason,
                )
                assertNull(
                    "In-memory B must remain stopReason == null while streaming",
                    harness.chatService.getConversationFlow(conv.id).value.messageNodes[1].messages[1].stopReason,
                )

                bProvisionalReady.complete(Unit)
                finishB.complete(Unit)
                harness.awaitIdle(conv.id)
                assertNull(
                    "After final completion B clears provisional INCOMPLETE on disk",
                    harness.repo.getConversationById(conv.id)!!.messageNodes[1].messages[1].stopReason,
                )

                // Part 2: Active historical ReplyPlan must reject restoreConfigurationConversation, selectMessageNode, deleteMessage!
                val u1 = UIMessage.user("u1")
                val a1 = UIMessage.assistant("a1")
                val u2 = UIMessage.user("u2")
                val a2 = UIMessage.assistant("a2")
                val histConv = harness.createAndOpenConversation(
                    nodes = listOf(u1.toMessageNode(), a1.toMessageNode(), u2.toMessageNode(), a2.toMessageNode()),
                )
                harness.chatService.regenerateAtMessage(histConv.id, a1, regenerateAssistantMsg = true)
                harness.awaitCondition("historical ReplyPlan active with staged candidate") {
                    val live = harness.chatService.getConversationFlow(histConv.id).value
                    live.messageNodes.getOrNull(1)?.messages?.any { it.toText() == "Historical candidate" } == true
                }

                val restoreErr = runCatching {
                    harness.chatService.restoreConfigurationConversation(histConv.id) { it.copy(title = "Blocked") }
                }.exceptionOrNull()
                assertTrue("Expected ConversationBusyException, got $restoreErr", restoreErr is ConversationBusyException)

                val selectErr = runCatching {
                    harness.chatService.selectMessageNode(histConv.id, histConv.messageNodes[1].id, selectIndex = 0)
                }.exceptionOrNull()
                assertTrue("Expected ConversationBusyException, got $selectErr", selectErr is ConversationBusyException)

                val deleteErr = runCatching {
                    harness.chatService.deleteMessage(histConv.id, u2.id)
                }.exceptionOrNull()
                assertTrue("Expected ConversationBusyException, got $deleteErr", deleteErr is ConversationBusyException)

                harness.chatService.stopGeneration(histConv.id)
                harness.awaitIdle(histConv.id)
            } finally {
                harness.close()
            }
        }

    // ---- P1-5 Revision Cancel Closed Facts Survive onCompletion and Reach revision.settle ----

    @Test
    fun `P1-5 revision cancel Closed facts survive onCompletion and reach revision settle without polluting anchor`() =
        runBlocking {
            val candidatePublished = CompletableDeferred<Unit>()
            val capturedReqId = AtomicReference<String>()
            val provider = scriptedProvider(
                listOf(
                    { attempt, reqId, _, _, send ->
                        capturedReqId.set(reqId)
                        attempt?.writing()
                        try {
                            send(StreamChunk.TextStart("1"))
                            send(StreamChunk.TextDelta("1", "Revised candidate R"))
                            candidatePublished.complete(Unit)
                            awaitCancellation()
                        } finally {
                            // Post-cancel backfill facts arrive in finally after user stop!
                            attempt?.input = listOf(cliInput(reqId, call = "initial", bytes = 256))
                            attempt?.cliNotices = listOf(cliNotice(reqId, kind = "compacted"))
                        }
                    },
                )
            )
            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("p1-5-revision-cancel"),
                streamOutput = true,
                collaboration = CollaborationConfig(
                    mode = CollaborationMode.TRINE,
                    mainAware = true,
                    enabledSpecialistIds = setOf("editor"),
                ),
                customAgyProvider = provider,
                enableBoardSteward = true,
            )
            try {
                harness.start()
                val userMsg = UIMessage.user("Write chapter 1")
                val anchorDraft = UIMessage.assistant("Original anchor draft")
                val conv = harness.createAndOpenConversation(
                    nodes = listOf(userMsg.toMessageNode(), anchorDraft.toMessageNode()),
                )
                val liveConv = harness.chatService.getConversationFlow(conv.id).value
                val route = checkNotNull(harness.boardSteward!!.route(liveConv))
                val report = CompanionReport(
                    id = "${conv.id}:rep-1",
                    replySeq = 1L,
                    anchor = anchorDraft.id.toString(),
                    branch = me.rerere.rikkihub.data.board.CompanionRoute.fingerprint(
                        me.rerere.rikkihub.data.board.StewardFeed.fedPathOf(liveConv.currentMessages)
                    ),
                    mode = CollaborationMode.TRINE,
                    specialistName = "editor",
                    findings = listOf(
                        CompanionReport.Finding(
                            severity = CompanionReport.Severity.CRITICAL,
                            summary = "Fix tone",
                            detail = "Keep consistent voice",
                        )
                    ),
                    createdAt = 1L,
                    target = route.encodeDestination(),
                )
                harness.stewardDao.upsertMessage(
                    BoardStewardMessageEntity(
                        conversationId = conv.id.toString(),
                        seq = 1L,
                        kind = CompanionEngine.KIND_STEWARD,
                        status = "DONE",
                        message = "{}",
                        createdAt = 1L,
                        report = JsonInstant.encodeToString(CompanionReport.serializer(), report),
                    )
                )

                val started = harness.chatService.reviseFromReport(conv.id, report.id)
                assertTrue("reviseFromReport must start", started)
                candidatePublished.await()
                harness.awaitCondition("candidate R published on tree") {
                    harness.chatService.getConversationFlow(conv.id).value.messageNodes[1].messages.size == 2
                }
                harness.chatService.stopGeneration(conv.id)
                harness.awaitIdle(conv.id)

                val persisted = checkNotNull(harness.repo.getConversationById(conv.id))
                val node = persisted.messageNodes[1]
                assertEquals(2, node.messages.size)
                val anchorAfter = node.messages.first { it.id == anchorDraft.id }
                val candidateR = node.messages.first { it.id != anchorDraft.id }
                assertTrue("Anchor must never be polluted by revision facts", anchorAfter.cliInput.isEmpty())
                assertTrue("Anchor must never be polluted by revision notices", anchorAfter.cliNotices.isEmpty())
                assertEquals(
                    "Post-cancel Closed cliInput must survive onCompletion into settled candidate R",
                    listOf(capturedReqId.get()),
                    candidateR.cliInput.map { it.attempt },
                )
                assertEquals(
                    "Post-cancel Closed cliNotices must survive onCompletion into settled candidate R",
                    listOf(capturedReqId.get()),
                    candidateR.cliNotices.map { it.attempt },
                )
                assertNotNull("Cancelled candidate R stays frozen", candidateR.stopped)
            } finally {
                harness.close()
            }
        }

    // ---- P1-11 Strip Newly-Added Unexecuted Tool Half-Frames Before SETTLED ----

    @Test
    fun `P1-11 Text plus ToolCallStart followed by cancel or failure strips incomplete tool while keeping step-1 executed tool`() =
        runBlocking {
            val step2Ready = CompletableDeferred<Unit>()
            val toolCallArgs = """{"x":"1"}"""
            val provider = scriptedProvider(
                listOf(
                    // Turn 1 (cancel): Text + ToolCallStart -> cancelled before ToolCallEnd
                    { attempt, _, _, _, send ->
                        attempt?.writing()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "Step 2 visible body"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.ToolCallStart("call-half-1", "time_info"))
                        step2Ready.complete(Unit)
                        awaitCancellation()
                    },
                    // Turn 2 (failure): Text + ToolCallStart -> throws CliContentSafetyException
                    { attempt, _, _, _, send ->
                        attempt?.writing()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "Step 2 before fail"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.ToolCallStart("call-half-2", "time_info"))
                        throw CliContentSafetyException()
                    },
                )
            )
            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("p1-11-strip-tools"),
                streamOutput = true,
                customAgyProvider = provider,
            )
            try {
                harness.start()
                // Seed a conversation with Step 1's already-executed tool on an assistant message,
                // OR verify via GenerationLoop directly with stepBase + ChatService!
                // First verify via ChatService (fresh turn cancel & failure):
                val conv1 = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv1.id, listOf(UIMessagePart.Text("run tool")))
                withTimeout(15_000L) { step2Ready.await() }
                harness.awaitCondition("step 2 visible text published without unexecuted tool") {
                    val live = harness.chatService.getConversationFlow(conv1.id).value
                    val reply = live.messageNodes.getOrNull(1)?.currentMessage
                    reply?.toText() == "Step 2 visible body"
                }
                // Even during PREVIEW, unexecuted tool half-frame must NOT be published.
                assertTrue(
                    harness.chatService.getConversationFlow(conv1.id).value.messageNodes[1]
                        .currentMessage.getTools().isEmpty()
                )
                harness.chatService.stopGeneration(conv1.id)
                harness.awaitIdle(conv1.id)
                val cancelReply = checkNotNull(harness.repo.getConversationById(conv1.id)).messageNodes[1].currentMessage
                assertEquals("Step 2 visible body", cancelReply.toText())
                assertTrue("Incomplete unexecuted tool must be stripped on cancel", cancelReply.getTools().isEmpty())

                val conv2 = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv2.id, listOf(UIMessagePart.Text("run tool fail")))
                harness.awaitCondition("conv2 failed and idle") {
                    harness.chatService.getGenerationJobStateFlow(conv2.id).first() == null &&
                        (harness.repo.getConversationById(conv2.id)?.messageNodes?.size ?: 0) >= 2
                }
                val failReply = checkNotNull(harness.repo.getConversationById(conv2.id)).messageNodes[1].currentMessage
                assertEquals("Step 2 before fail", failReply.toText())
                assertTrue("Incomplete unexecuted tool must be stripped on failure", failReply.getTools().isEmpty())
                assertEquals(MessageStopReason.CONTENT_FILTER, failReply.stopReason)

                // Now verify multi-step preservation via GenerationLoop directly: Step 1 executed tool stays intact
                // while Step 2's incomplete ToolCallStart is stripped on BOTH cancel and failure!
                val executedStep1Tool = UIMessagePart.Tool(
                    toolCallId = "call-step1",
                    toolName = "echo_tool",
                    input = toolCallArgs,
                    output = listOf(UIMessagePart.Text("step1-ok")),
                )
                val step1Assistant = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(executedStep1Tool),
                )
                val dummyTool = Tool(
                    name = "echo_tool",
                    description = "echo",
                    parameters = { InputSchema.Obj(JsonObject(emptyMap())) },
                    execute = { listOf(UIMessagePart.Text("step1-ok")) },
                )
                for (isCancel in listOf(true, false)) {
                    val frames = mutableListOf<me.rerere.rikkihub.data.ai.AgyReplyFrame>()
                    val step2Provider = scriptedProvider(
                        listOf(
                            { attempt, _, _, _, send ->
                                attempt?.writing()
                                send(StreamChunk.TextStart("1"))
                                send(StreamChunk.TextDelta("1", "After step 1"))
                                send(StreamChunk.TextEnd("1"))
                                send(StreamChunk.ToolCallStart("call-step2-half", "echo_tool"))
                                if (isCancel) throw CancellationException("stopped")
                                else throw CliContentSafetyException()
                            },
                        )
                    )
                    val loop = GenerationLoop(
                        context = harness.app,
                        providerManager = ProviderManager(OkHttpClient(), harness.app.cacheDir, harness.app.filesDir).apply {
                            registerProvider("antigravity_cli", step2Provider)
                        },
                        json = JsonInstant,
                    )
                    runCatching {
                        loop.generateTextObserved(
                            settings = harness.settingsStore.settingsSnapshot(),
                            model = harness.model,
                            messages = listOf(UIMessage.user("go"), step1Assistant),
                            assistant = harness.assistant,
                            tools = listOf(dummyTool),
                            onAgyReply = { frames += it },
                        ).collect {}
                    }
                    val update = frames.filterIsInstance<me.rerere.rikkihub.data.ai.AgyReplyFrame.Update>()
                        .last { it.phase == if (isCancel) me.rerere.rikkihub.data.ai.AgyReplyFrame.Phase.CANCELLED else me.rerere.rikkihub.data.ai.AgyReplyFrame.Phase.FAILED }
                    val msg = update.frame.messages.last()
                    assertEquals("After step 1", msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text })
                    val tools = msg.getTools()
                    assertEquals("Only step-1 executed tool must remain (isCancel=$isCancel)", 1, tools.size)
                    assertEquals("call-step1", tools.single().toolCallId)
                    assertTrue(tools.single().isExecuted)
                }
            } finally {
                harness.close()
            }
        }

    // ---- P2-2 Closed Rebuilds / Clears lastUsage Based on finalUsageComplete ----

    @Test
    fun `P2-2 Closed rebuilds lastUsage when finalUsageComplete is true and clears lastUsage when false`() =
        runBlocking {
            val completeReady = CompletableDeferred<Unit>()
            val incompleteReady = CompletableDeferred<Unit>()
            val provider = scriptedProvider(
                listOf(
                    // Case 1: initial 100/5 -> cancel corrected 100/9 with finalUsageComplete = true
                    { attempt, _, _, _, send ->
                        attempt?.writing()
                        try {
                            send(StreamChunk.TextStart("1"))
                            send(StreamChunk.TextDelta("1", "Complete usage reply"))
                            send(StreamChunk.Usage(UsageUpdate(promptTokens = 100, completionTokens = 5)))
                            completeReady.complete(Unit)
                            awaitCancellation()
                        } finally {
                            attempt?.finalUsage = TokenUsage(promptTokens = 100, completionTokens = 9, totalTokens = 109)
                            attempt?.finalUsageComplete = true
                        }
                    },
                    // Case 2: initial 100/5 -> cancel corrected 100/9 with finalUsageComplete = false
                    { attempt, _, _, _, send ->
                        attempt?.writing()
                        try {
                            send(StreamChunk.TextStart("1"))
                            send(StreamChunk.TextDelta("1", "Incomplete usage reply"))
                            send(StreamChunk.Usage(UsageUpdate(promptTokens = 100, completionTokens = 5)))
                            incompleteReady.complete(Unit)
                            awaitCancellation()
                        } finally {
                            attempt?.finalUsage = TokenUsage(promptTokens = 100, completionTokens = 9, totalTokens = 109)
                            attempt?.finalUsageComplete = false
                        }
                    },
                )
            )
            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("p2-2-usage"),
                streamOutput = true,
                customAgyProvider = provider,
            )
            try {
                harness.start()
                // Case 1: finalUsageComplete = true
                val conv1 = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv1.id, listOf(UIMessagePart.Text("u1")))
                completeReady.await()
                harness.awaitCondition("case 1 initial preview persisted") {
                    harness.repo.getConversationById(conv1.id)?.messageNodes?.getOrNull(1)
                        ?.currentMessage?.toText() == "Complete usage reply"
                }
                harness.chatService.stopGeneration(conv1.id)
                harness.awaitIdle(conv1.id)
                val msg1 = checkNotNull(harness.repo.getConversationById(conv1.id)).messageNodes[1].currentMessage
                assertEquals(TokenUsage(100, 9, 0, 109), msg1.usage)
                assertEquals(TokenUsage(100, 9, 0, 109), msg1.lastUsage)
                assertEquals(false, msg1.usageComplete)

                // Case 2: finalUsageComplete = false clears stale lastUsage (100/5) -> null!
                val conv2 = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv2.id, listOf(UIMessagePart.Text("u2")))
                incompleteReady.await()
                harness.awaitCondition("case 2 initial preview persisted") {
                    harness.repo.getConversationById(conv2.id)?.messageNodes?.getOrNull(1)
                        ?.currentMessage?.toText() == "Incomplete usage reply"
                }
                harness.chatService.stopGeneration(conv2.id)
                harness.awaitIdle(conv2.id)
                val msg2 = checkNotNull(harness.repo.getConversationById(conv2.id)).messageNodes[1].currentMessage
                assertEquals(TokenUsage(100, 9, 0, 109), msg2.usage)
                assertNull("Incomplete finalUsage must clear stale lastUsage", msg2.lastUsage)
                assertEquals(false, msg2.usageComplete)
            } finally {
                harness.close()
            }
        }

    private suspend fun beginScriptedWrite(attempt: AgyProviderAttempt?, reqId: String) {
        val dispatch = attempt?.dispatch
        if (dispatch != null && !dispatch.attempted) {
            dispatch.verify()
            dispatch.prepare(reqId, "session-$reqId")
            dispatch.checkSync()
        }
        attempt?.writing()
    }

    // ---- R3 New P0-1: Multi-Step Tool Reuse Same ID + Split <think> Rollback ----

    @Test
    fun `R3 P0-1 multi-step tool split think rollback preserves Step 1 tools across recovery stop and reset`() =
        runBlocking {
            val recoverOpenSeen = CompletableDeferred<Unit>()
            val recoverRolledBack = CompletableDeferred<Unit>()
            val stopOpenSeen = CompletableDeferred<Unit>()
            val resetOpenSeen = CompletableDeferred<Unit>()
            val resetRolledBack = CompletableDeferred<Unit>()

            val provider = scriptedProvider(
                listOf(
                    // Case 1 Step 1: tool-only call executes get_time_info (so Step 2's "<think>" is the first non-blank Text part)
                    { attempt, reqId, _, _, send ->
                        beginScriptedWrite(attempt, reqId)
                        send(StreamChunk.ToolCallStart("call-time-1", BuiltinToolIds.GET_TIME_INFO, toolCallId = "call-time-1"))
                        send(StreamChunk.ToolCallDelta("call-time-1", inputDelta = "{}"))
                        send(StreamChunk.ToolCallEnd("call-time-1"))
                        send(StreamChunk.Finish("tool_calls", reqId, "agy-test-model"))
                    },
                    // Case 1 Step 2: "<" -> "think>internal</think>" (in-place rollback!) -> real final answer
                    { attempt, reqId, _, _, send ->
                        beginScriptedWrite(attempt, reqId)
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "<"))
                        recoverOpenSeen.await()
                        send(StreamChunk.TextDelta("1", "think>internal reasoning</think>"))
                        recoverRolledBack.await()
                        send(StreamChunk.TextDelta("1", "Final answer after think"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Finish("end_turn", reqId, "agy-test-model"))
                    },
                    // Case 2 Step 1: tool-only call executes get_time_info before user stop
                    { attempt, reqId, _, _, send ->
                        beginScriptedWrite(attempt, reqId)
                        send(StreamChunk.ToolCallStart("call-time-stop", BuiltinToolIds.GET_TIME_INFO, toolCallId = "call-time-stop"))
                        send(StreamChunk.ToolCallDelta("call-time-stop", inputDelta = "{}"))
                        send(StreamChunk.ToolCallEnd("call-time-stop"))
                        send(StreamChunk.Finish("tool_calls", reqId, "agy-test-model"))
                    },
                    // Case 2 Step 2: "<" -> user stop -> cancel drains "think>hidden</think>" -> in-place frozen restore!
                    { attempt, reqId, _, _, send ->
                        beginScriptedWrite(attempt, reqId)
                        try {
                            send(StreamChunk.TextStart("1"))
                            send(StreamChunk.TextDelta("1", "<"))
                            stopOpenSeen.await()
                            awaitCancellation()
                        } finally {
                            send(StreamChunk.TextDelta("1", "think>hidden during stop</think>"))
                            send(StreamChunk.TextEnd("1"))
                        }
                    },
                    // Case 3 Step 1: tool-only call executes get_time_info before Reset
                    { attempt, reqId, _, _, send ->
                        beginScriptedWrite(attempt, reqId)
                        send(StreamChunk.ToolCallStart("call-time-reset", BuiltinToolIds.GET_TIME_INFO, toolCallId = "call-time-reset"))
                        send(StreamChunk.ToolCallDelta("call-time-reset", inputDelta = "{}"))
                        send(StreamChunk.ToolCallEnd("call-time-reset"))
                        send(StreamChunk.Finish("tool_calls", reqId, "agy-test-model"))
                    },
                    // Case 3 Step 2: "<" -> "think>internal</think>" -> Reset -> real final answer
                    { attempt, reqId, _, _, send ->
                        beginScriptedWrite(attempt, reqId)
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "<"))
                        resetOpenSeen.await()
                        send(StreamChunk.TextDelta("1", "think>internal before reset</think>"))
                        resetRolledBack.await()
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.TextStart("2"))
                        send(StreamChunk.TextDelta("2", "Recovered after reset"))
                        send(StreamChunk.TextEnd("2"))
                        send(StreamChunk.Finish("end_turn", reqId, "agy-test-model"))
                    },
                )
            )
            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("r3-p0-1-multistep-think"),
                streamOutput = true,
                customAgyProvider = provider,
                localToolOptions = listOf(LocalToolOption.TimeInfo),
            )
            try {
                harness.start()

                fun UIMessage.joinedTextParts(): String =
                    parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

                // ---- Case 1: Normal multi-step recovery ----
                val conv1 = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv1.id, listOf(UIMessagePart.Text("Check time and explain")))
                harness.awaitCondition("case 1 step 2 provisional '<' appended after executed tool") {
                    val msg = harness.chatService.getConversationFlow(conv1.id).value.messageNodes.getOrNull(1)?.currentMessage
                    msg != null &&
                        msg.getTools().any { it.toolCallId == "call-time-1" && it.isExecuted } &&
                        msg.joinedTextParts() == "<"
                }
                val step1Id1 = harness.chatService.getConversationFlow(conv1.id).value.messageNodes[1].currentMessage.id
                recoverOpenSeen.complete(Unit)
                harness.awaitCondition("case 1 step 2 rolled back in-place preserving Step 1 tool") {
                    val nodes = harness.chatService.getConversationFlow(conv1.id).value.messageNodes
                    val msg = nodes.getOrNull(1)?.currentMessage
                    nodes.size == 2 &&
                        msg != null &&
                        msg.id == step1Id1 &&
                        msg.joinedTextParts().isEmpty() &&
                        msg.getTools().singleOrNull()?.let { it.toolCallId == "call-time-1" && it.isExecuted } == true
                }
                recoverRolledBack.complete(Unit)
                harness.awaitIdle(conv1.id)
                assertTrue(
                    "Case 1 must have zero errors, got ${harness.chatService.errors.value}",
                    harness.chatService.errors.value.none { it.conversationId == conv1.id },
                )
                val persisted1 = checkNotNull(harness.repo.getConversationById(conv1.id))
                assertEquals(2, persisted1.messageNodes.size)
                assertEquals(1, persisted1.messageNodes[1].messages.size)
                val msg1 = persisted1.messageNodes[1].currentMessage
                assertEquals(step1Id1, msg1.id)
                assertEquals("Final answer after think", msg1.joinedTextParts())
                val tool1 = msg1.getTools().single()
                assertEquals("call-time-1", tool1.toolCallId)
                assertTrue("Step 1 executed tool must survive", tool1.isExecuted && tool1.output.isNotEmpty())
                assertNull(msg1.stopReason)

                // ---- Case 2: User stop during Step 2 "<" preview -> in-place rollback preserves stopped != null ----
                val conv2 = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv2.id, listOf(UIMessagePart.Text("Check time then stop")))
                harness.awaitCondition("case 2 step 2 provisional '<' appended after executed tool") {
                    val msg = harness.chatService.getConversationFlow(conv2.id).value.messageNodes.getOrNull(1)?.currentMessage
                    msg != null &&
                        msg.getTools().any { it.toolCallId == "call-time-stop" && it.isExecuted } &&
                        msg.joinedTextParts() == "<"
                }
                val step1Id2 = harness.chatService.getConversationFlow(conv2.id).value.messageNodes[1].currentMessage.id
                stopOpenSeen.complete(Unit)
                harness.chatService.stopGeneration(conv2.id)
                harness.awaitIdle(conv2.id)
                assertTrue(
                    "Case 2 must have zero errors, got ${harness.chatService.errors.value}",
                    harness.chatService.errors.value.none { it.conversationId == conv2.id },
                )
                val live2 = harness.chatService.getConversationFlow(conv2.id).value
                val persisted2 = checkNotNull(harness.repo.getConversationById(conv2.id))
                for ((label, state) in listOf("live" to live2, "persisted" to persisted2)) {
                    assertEquals("$label: node must survive stop rollback", 2, state.messageNodes.size)
                    val node = state.messageNodes[1]
                    assertEquals("$label: single message version preserved", 1, node.messages.size)
                    val msg = node.currentMessage
                    assertEquals("$label: same message ID", step1Id2, msg.id)
                    assertTrue("$label: provisional '<' must be rolled back", msg.joinedTextParts().isEmpty())
                    val tool = msg.getTools().single()
                    assertEquals("$label: Step 1 tool preserved", "call-time-stop", tool.toolCallId)
                    assertTrue("$label: Step 1 tool output preserved", tool.isExecuted && tool.output.isNotEmpty())
                    assertNotNull("$label: stopped freeze must be preserved after in-place rollback", msg.stopped)
                }

                // ---- Case 3: Step 2 "<" -> "think>...</think>" -> Reset -> final answer ----
                val conv3 = harness.createAndOpenConversation()
                harness.chatService.sendMessage(conv3.id, listOf(UIMessagePart.Text("Check time then reset")))
                harness.awaitCondition("case 3 step 2 provisional '<' appended after executed tool") {
                    val msg = harness.chatService.getConversationFlow(conv3.id).value.messageNodes.getOrNull(1)?.currentMessage
                    msg != null &&
                        msg.getTools().any { it.toolCallId == "call-time-reset" && it.isExecuted } &&
                        msg.joinedTextParts() == "<"
                }
                val step1Id3 = harness.chatService.getConversationFlow(conv3.id).value.messageNodes[1].currentMessage.id
                resetOpenSeen.complete(Unit)
                harness.awaitCondition("case 3 step 2 rolled back in-place before Reset") {
                    val nodes = harness.chatService.getConversationFlow(conv3.id).value.messageNodes
                    val msg = nodes.getOrNull(1)?.currentMessage
                    nodes.size == 2 &&
                        msg != null &&
                        msg.id == step1Id3 &&
                        msg.joinedTextParts().isEmpty() &&
                        msg.getTools().singleOrNull()?.let { it.toolCallId == "call-time-reset" && it.isExecuted } == true
                }
                resetRolledBack.complete(Unit)
                harness.awaitIdle(conv3.id)
                assertTrue(
                    "Case 3 must have zero errors, got ${harness.chatService.errors.value}",
                    harness.chatService.errors.value.none { it.conversationId == conv3.id },
                )
                val persisted3 = checkNotNull(harness.repo.getConversationById(conv3.id))
                assertEquals(2, persisted3.messageNodes.size)
                assertEquals(1, persisted3.messageNodes[1].messages.size)
                val msg3 = persisted3.messageNodes[1].currentMessage
                assertEquals(step1Id3, msg3.id)
                assertEquals("Recovered after reset", msg3.joinedTextParts())
                assertEquals("call-time-reset", msg3.getTools().single().toolCallId)
                assertTrue(msg3.getTools().single().isExecuted)
                assertNull(msg3.stopReason)
            } finally {
                harness.close()
            }
        }

    @Test
    fun `R3 P0-1 historical ReplyPlan multi-step A0 to A1 tool plus Step 2 split think preserves plan attempts and commits`() =
        runBlocking {
            val openSeen = CompletableDeferred<Unit>()
            val rolledBack = CompletableDeferred<Unit>()
            val provider = scriptedProvider(
                listOf(
                    // Step 1: A0 -> Reset -> A1 (tool-only call executing get_time_info) staged in ReplyPlan.attempts = [A0, A1]
                    { attempt, reqId, _, _, send ->
                        attempt?.writing()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "Historical A0 draft"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Reset)
                        send(StreamChunk.ToolCallStart("call-hist-time", BuiltinToolIds.GET_TIME_INFO, toolCallId = "call-hist-time"))
                        send(StreamChunk.ToolCallDelta("call-hist-time", inputDelta = "{}"))
                        send(StreamChunk.ToolCallEnd("call-hist-time"))
                        send(StreamChunk.Finish("tool_calls", reqId, "agy-test-model"))
                    },
                    // Step 2 (reusing A1 ID): "<" -> "think>secret</think>" -> real body
                    { attempt, reqId, _, _, send ->
                        attempt?.writing()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "<"))
                        openSeen.await()
                        send(StreamChunk.TextDelta("1", "think>historical secret</think>"))
                        rolledBack.await()
                        send(StreamChunk.TextDelta("1", "Historical A1 final body"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.Finish("end_turn", reqId, "agy-test-model"))
                    },
                )
            )
            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("r3-p0-1-hist-replyplan-think"),
                streamOutput = true,
                customAgyProvider = provider,
                localToolOptions = listOf(LocalToolOption.TimeInfo),
            )
            try {
                harness.start()
                fun UIMessage.joinedTextParts(): String =
                    parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
                val u1 = UIMessage.user("u1")
                val origA = UIMessage.assistant("Original historical answer")
                val u2 = UIMessage.user("u2")
                val oldTail = UIMessage.assistant("Old tail answer")
                val histConv = harness.createAndOpenConversation(
                    nodes = listOf(u1.toMessageNode(), origA.toMessageNode(), u2.toMessageNode(), oldTail.toMessageNode()),
                )

                harness.chatService.regenerateAtMessage(histConv.id, origA, regenerateAssistantMsg = true)
                harness.awaitCondition("Step 2 provisional '<' appended onto A1 in historical anchor node") {
                    val anchor = harness.chatService.getConversationFlow(histConv.id).value.messageNodes.getOrNull(1)
                    val a1 = anchor?.messages?.getOrNull(2)
                    anchor != null &&
                        anchor.messages.size == 3 &&
                        a1 != null &&
                        a1.getTools().any { it.toolCallId == "call-hist-time" && it.isExecuted } &&
                        a1.joinedTextParts() == "<"
                }
                val a0Id = harness.chatService.getConversationFlow(histConv.id).value.messageNodes[1].messages[1].id
                val a1Id = harness.chatService.getConversationFlow(histConv.id).value.messageNodes[1].messages[2].id
                openSeen.complete(Unit)

                harness.awaitCondition("Step 2 rolled back in-place keeping A1 intact in anchor node") {
                    val anchor = harness.chatService.getConversationFlow(histConv.id).value.messageNodes.getOrNull(1)
                    val a1 = anchor?.messages?.getOrNull(2)
                    anchor != null &&
                        anchor.messages.size == 3 &&
                        anchor.selectIndex == 2 &&
                        a1 != null &&
                        a1.id == a1Id &&
                        a1.joinedTextParts().isEmpty() &&
                        a1.getTools().singleOrNull()?.let { it.toolCallId == "call-hist-time" && it.isExecuted } == true
                }
                rolledBack.complete(Unit)
                harness.awaitIdle(histConv.id)

                assertTrue(
                    "Historical multi-step must commit cleanly with zero errors, got ${harness.chatService.errors.value}",
                    harness.chatService.errors.value.none { it.conversationId == histConv.id },
                )
                val persisted = checkNotNull(harness.repo.getConversationById(histConv.id))
                assertEquals("Historical regenerate must commit and replace old tail", 2, persisted.messageNodes.size)
                val anchor = persisted.messageNodes[1]
                assertEquals("Anchor must keep [origA, A0, A1]", 3, anchor.messages.size)
                assertEquals(2, anchor.selectIndex)
                assertEquals(origA.id, anchor.messages[0].id)
                assertEquals(a0Id, anchor.messages[1].id)
                assertEquals("Historical A0 draft", anchor.messages[1].joinedTextParts())
                assertEquals(MessageStopReason.INCOMPLETE, anchor.messages[1].stopReason)
                val committedA1 = anchor.messages[2]
                assertEquals(a1Id, committedA1.id)
                assertEquals("Historical A1 final body", committedA1.joinedTextParts())
                assertEquals("call-hist-time", committedA1.getTools().single().toolCallId)
                assertTrue(committedA1.getTools().single().isExecuted)
                assertNull(committedA1.stopReason)
            } finally {
                harness.close()
            }
        }

    // ---- R3 New P1-1: Historical Regenerate Paused at AWAITING_APPROVAL Reports PENDING_APPROVAL ----

    @Test
    fun `R3 P1-1 historical regenerate paused at AWAITING_APPROVAL reports PENDING_APPROVAL not GENERATING`() =
        runBlocking {
            val askInputJson = """{"questions":[{"id":"q1","question":"确认继续吗？","selection_type":"text"}]}"""
            val provider = scriptedProvider(
                listOf(
                    { attempt, reqId, _, _, send ->
                        attempt?.writing()
                        send(StreamChunk.TextStart("1"))
                        send(StreamChunk.TextDelta("1", "Need approval on historical branch"))
                        send(StreamChunk.TextEnd("1"))
                        send(StreamChunk.ToolCallStart("call-hist-ask", BuiltinToolIds.ASK_USER, toolCallId = "call-hist-ask"))
                        send(StreamChunk.ToolCallDelta("call-hist-ask", inputDelta = askInputJson))
                        send(StreamChunk.ToolCallEnd("call-hist-ask"))
                        send(StreamChunk.Finish("tool_calls", reqId, "agy-test-model"))
                    },
                )
            )
            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("r3-p1-1-pending-approval-busy"),
                streamOutput = true,
                customAgyProvider = provider,
                localToolOptions = listOf(LocalToolOption.AskUser),
            )
            try {
                harness.start()
                val u1 = UIMessage.user("u1")
                val origA = UIMessage.assistant("origA")
                val u2 = UIMessage.user("u2")
                val oldTail = UIMessage.assistant("oldTail")
                val histConv = harness.createAndOpenConversation(
                    nodes = listOf(u1.toMessageNode(), origA.toMessageNode(), u2.toMessageNode(), oldTail.toMessageNode()),
                )

                harness.chatService.regenerateAtMessage(histConv.id, origA, regenerateAssistantMsg = true)
                harness.awaitCondition("historical regenerate paused at AWAITING_APPROVAL with job idle") {
                    val job = harness.chatService.getGenerationJobStateFlow(histConv.id).first()
                    val anchor = harness.chatService.getConversationFlow(histConv.id).value.messageNodes.getOrNull(1)
                    job == null && anchor?.messages?.any { msg ->
                        msg.getTools().any { it.toolCallId == "call-hist-ask" && it.isPending }
                    } == true
                }

                assertEquals("PENDING_APPROVAL", harness.chatService.managementBusyReason(histConv.id))

                val compressErr = runCatching {
                    harness.chatService.startCompression(histConv.id, CompressRequest(), CompressOrigin.APP)
                }.exceptionOrNull()
                assertTrue("requireIdle via startCompression must throw ConversationBusyException, got $compressErr", compressErr is ConversationBusyException)
                assertEquals(listOf("PENDING_APPROVAL"), (compressErr as ConversationBusyException).reasons)

                val restoreErr = runCatching {
                    harness.chatService.restoreConfigurationConversation(histConv.id) { it.copy(title = "Blocked") }
                }.exceptionOrNull()
                assertTrue("restoreConfigurationConversation must throw ConversationBusyException, got $restoreErr", restoreErr is ConversationBusyException)
                assertEquals(listOf("PENDING_APPROVAL"), (restoreErr as ConversationBusyException).reasons)

                val editErr = runCatching {
                    harness.chatService.editMessage(histConv.id, u2.id, listOf(UIMessagePart.Text("edited u2")))
                }.exceptionOrNull()
                assertTrue("editMessage must throw ConversationBusyException, got $editErr", editErr is ConversationBusyException)
                assertEquals(listOf("PENDING_APPROVAL"), (editErr as ConversationBusyException).reasons)

                val selectErr = runCatching {
                    harness.chatService.selectMessageNode(histConv.id, histConv.messageNodes[1].id, selectIndex = 0)
                }.exceptionOrNull()
                assertTrue("selectMessageNode must throw ConversationBusyException, got $selectErr", selectErr is ConversationBusyException)
                assertEquals(listOf("PENDING_APPROVAL"), (selectErr as ConversationBusyException).reasons)

                val deleteErr = runCatching {
                    harness.chatService.deleteMessage(histConv.id, u2.id)
                }.exceptionOrNull()
                assertTrue("deleteMessage must throw ConversationBusyException, got $deleteErr", deleteErr is ConversationBusyException)
                assertEquals(listOf("PENDING_APPROVAL"), (deleteErr as ConversationBusyException).reasons)
            } finally {
                harness.close()
            }
        }

    @Test
    fun `R4 non-streaming awaitCancellation user stop after dispatch prepare settles WRITING receipt to UNCONFIRMED`() =
        runBlocking {
            val bReadyToStop = CompletableDeferred<Unit>()
            val aText = "非流式旧版A正文"
            val bInitial = "非流式新版B可见输出"
            val bTail = "——取消排空尾段"
            val provider = scriptedProvider(
                listOf(
                    { attempt, reqId, _, _, send ->
                        val dispatch = attempt?.dispatch
                        val owner = currentCoroutineContext()
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            dispatch?.verify()
                            if (dispatch != null && !dispatch.attempted) {
                                dispatch.prepare(reqId, "synth-acp-$reqId")
                            }
                            dispatch?.checkSync()
                            attempt?.writing()
                        }
                        try {
                            send(StreamChunk.TextStart("1"))
                            send(StreamChunk.TextDelta("1", aText))
                            send(StreamChunk.TextEnd("1"))
                            send(StreamChunk.Reset)
                            send(StreamChunk.TextStart("2"))
                            send(StreamChunk.TextDelta("2", bInitial))
                            send(StreamChunk.Usage(UsageUpdate(promptTokens = 60, completionTokens = 5)))
                            bReadyToStop.complete(Unit)
                            kotlinx.coroutines.awaitCancellation()
                        } finally {
                            attempt?.pending?.offered(StreamChunk.TextDelta("2", bTail))
                            attempt?.finalUsage = TokenUsage(promptTokens = 60, completionTokens = 12, totalTokens = 72)
                            attempt?.finalUsageComplete = true
                        }
                    },
                )
            )
            val harness = RealChatServiceTestHarness(
                rootDir = tempFolder.newFolder("r4-nonstream-awaitcancel-stop"),
                streamOutput = false,
                customAgyProvider = provider,
            )
            try {
                harness.start()
                val conv = harness.createAndOpenConversation()
                val sendDeferred = harness.chatService.sendMessage(conv.id, listOf(UIMessagePart.Text("非流式停止并排空B")))
                assertNotNull(sendDeferred)
                withTimeout(10_000L) { sendDeferred!!.await() }

                harness.awaitCondition("A sealed on disk before stop") {
                    val saved = harness.repo.getConversationById(conv.id)
                    val msg = saved?.messageNodes?.getOrNull(1)?.messages?.singleOrNull()
                    msg != null && msg.toText() == aText && msg.finishedAt != null
                }
                withTimeout(10_000L) { bReadyToStop.await() }

                val preReceipts = harness.db.receipts.values.filter { it.domain == "CHAT_SEND" }
                assertEquals("WRITING", preReceipts.single().phase)

                harness.chatService.markGenerationStopped(conv.id)
                harness.chatService.stopGeneration(conv.id)
                harness.awaitIdle(conv.id)

                val stopErrors = harness.chatService.errors.value.filter { it.conversationId == conv.id }
                assertTrue("Expected zero errors on stop, got $stopErrors", stopErrors.isEmpty())

                val postReceipts = harness.db.receipts.values.filter { it.domain == "CHAT_SEND" }
                assertEquals("Post-write cancel receipt must be UNCONFIRMED, got $postReceipts", "UNCONFIRMED", postReceipts.single().phase)
                val persisted = checkNotNull(harness.repo.getConversationById(conv.id))
                val node = persisted.messageNodes[1]
                assertEquals(2, node.messages.size)
                assertEquals(aText, node.messages[0].toText())
                assertEquals(bInitial + bTail, node.messages[1].toText())
                assertNotNull(node.messages[1].stopped)
                assertEquals(TokenUsage(promptTokens = 60, completionTokens = 12, totalTokens = 72), node.messages[1].usage)
                assertEquals(TokenUsage(promptTokens = 60, completionTokens = 12, totalTokens = 72), node.messages[1].lastUsage)
            } finally {
                harness.close()
            }
        }

    @Test
    fun `R5 finishGenerationAfterStream awaits unjoined save children under cancelled coroutine without throwing JobCancellationException`() =
        runBlocking {
            val convId = Uuid.random()
            val initial = Conversation(
                id = convId,
                assistantId = Uuid.random(),
                title = "R5 finishGeneration coroutineScope",
                messageNodes = listOf(
                    UIMessage.user("hello").toMessageNode(),
                    UIMessage.assistant("partial").toMessageNode(),
                ),
            )
            val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val session = ConversationSession(
                    id = convId,
                    initial = initial,
                    scope = sessionScope,
                    onIdle = {},
                )
                val childFinished = AtomicBoolean(false)
                val saveFailureCalled = AtomicReference<Exception?>(null)
                val finishedHolder = AtomicReference<Conversation?>(null)
                val cancelledJob = launch(Dispatchers.Default) {
                    val stopCause = CancellationException("user stop")
                    coroutineContext[Job]!!.cancel(stopCause)
                    val result = session.finishGenerationAfterStream(
                        cause = stopCause,
                        save = {
                            CoroutineScope(currentCoroutineContext()).launch {
                                delay(25)
                                childFinished.set(true)
                            }
                        },
                        onSaveFailure = { err -> saveFailureCalled.set(err) },
                    )
                    finishedHolder.set(result)
                }
                withTimeout(5_000L) { cancelledJob.join() }

                assertNull(
                    "finishGenerationAfterStream must not report save failure for unjoined child in NonCancellable save",
                    saveFailureCalled.get(),
                )
                assertTrue(
                    "finishGenerationAfterStream must await unjoined child launched inside save before returning",
                    childFinished.get(),
                )
                assertEquals(convId, finishedHolder.get()?.id)

                val ioFailure = AtomicReference<Exception?>(null)
                val ioResult = session.finishGenerationAfterStream(
                    cause = CancellationException("user stop"),
                    save = { throw IOException("simulated disk failure") },
                    onSaveFailure = { err -> ioFailure.set(err) },
                )
                assertTrue(
                    "Genuine IOException thrown by save when cause != null must still invoke onSaveFailure, got ${ioFailure.get()}",
                    ioFailure.get() is IOException,
                )
                assertEquals("simulated disk failure", ioFailure.get()?.message)
                assertEquals(convId, ioResult.id)
            } finally {
                sessionScope.cancel()
            }
        }
}

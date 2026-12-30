package me.rerere.rikkihub.data.repository

import android.content.ContentValues
import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.map
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.datastore.ConversationSortOrder
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeRunLogStore
import me.rerere.rikkihub.data.board.WorkArchive
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.AgyPendingTurn
import me.rerere.rikkihub.data.cli.AgyRevisionStore
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.fts.DEFAULT_SEARCH_LIMIT
import me.rerere.rikkihub.data.db.fts.FTS_REBUILD_OBJECT_KEY
import me.rerere.rikkihub.data.db.fts.FTS_REBUILD_PHASE_INCOMPLETE
import me.rerere.rikkihub.data.db.fts.FTS_REBUILD_RECEIPT_DOMAIN
import me.rerere.rikkihub.data.db.fts.FTS_REBUILD_RECEIPT_ID
import me.rerere.rikkihub.data.db.fts.IndexRebuildState
import me.rerere.rikkihub.data.db.fts.MessageFtsManager
import me.rerere.rikkihub.data.db.fts.exceedsLegacyFtsLimit
import me.rerere.rikkihub.data.db.fts.extractFtsText
import me.rerere.rikkihub.data.db.fts.MessageSearchSort
import me.rerere.rikkihub.data.db.fts.MessageSearchResult
import me.rerere.rikkihub.data.projects.isProjectPart
import me.rerere.rikkihub.data.model.addLocalFileUrls
import me.rerere.rikkihub.data.files.extractUploadRelativePath
import me.rerere.rikkihub.service.effectiveHistory
import me.rerere.rikkihub.data.db.fts.PersistedFtsEntry
import me.rerere.rikkihub.data.db.dao.ConversationDAO
import me.rerere.rikkihub.data.db.dao.ConversationInvalidationRow
import me.rerere.rikkihub.data.db.dao.FavoriteDAO
import me.rerere.rikkihub.data.favorite.NodeFavoriteAdapter
import me.rerere.rikkihub.data.db.dao.ActiveMessageNodeRow
import me.rerere.rikkihub.data.db.dao.MessageNodeDAO
import me.rerere.rikkihub.data.db.entity.AttachmentRetentionEntity
import me.rerere.rikkihub.data.db.entity.ConversationEntity
import me.rerere.rikkihub.data.db.entity.MessageNodeEntity
import me.rerere.ai.ui.decodeStoredMessages
import me.rerere.rikkihub.data.db.entity.OperationReceiptEntity
import me.rerere.rikkihub.data.db.entity.ReplyTurnEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.ChatWorkspaceSelection
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.LockedWorkspaceMutation
import me.rerere.rikkihub.data.model.decodeWorkspaceSelectionColumn
import me.rerere.rikkihub.data.model.encodeWorkspaceSelectionColumn
import me.rerere.rikkihub.data.model.isWorkspaceLocked
import me.rerere.rikkihub.data.model.isWorkspaceSelectionCorrupted
import me.rerere.rikkihub.data.model.normalizeWorkspaceIdsWithReport
import me.rerere.rikkihub.data.model.workspaceIds
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.model.Folder
import me.rerere.rikkihub.data.model.localFileUrls
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.ReplyPoint
import me.rerere.rikkihub.data.mutation.ConversationVersion
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.sync.detachedForImport
import me.rerere.rikkihub.data.sync.detachedForWorkspaceChange
import me.rerere.rikkihub.data.sync.refreshReplyPolicies
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.HistoryRef
import me.rerere.rikkihub.service.agyQuestion
import me.rerere.rikkihub.service.isAgyLocalCommand
import me.rerere.rikkihub.service.workspaceTarget
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.lang.ref.WeakReference
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

class ConversationRepository(
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val database: AppDatabase,
    private val filesManager: FilesManager,
    private val messageFtsManager: MessageFtsManager,
    noBackupDir: File? = null,
    private val agyProfiles: AgyProfileStore? = null,
    private val settingsFlow: StateFlow<Settings>? = null,
    private val clearFreehand: (String) -> Unit = {},
    private val stopBackgroundTasksForConversation: (suspend (Uuid) -> Unit)? = null,
    private val purgeBackgroundTasksForConversation: (suspend (String) -> Unit)? = null,
) {
    private val revisions = noBackupDir?.let(::AgyRevisionStore)
    private val localChatRoot = noBackupDir

    private fun forgetLocalChatData(id: String) {
        val root = localChatRoot ?: return
        for (category in listOf("configuration-results", "chat-drafts", DraftHandoffStore.DIRECTORY)) {
            val folder = root.resolve(category).resolve(id)
            if (folder.exists()) me.rerere.workspace.WorkspaceSafeDelete.deleteTreeNoFollow(folder)
        }
    }

    companion object {
        private const val TAG = "ConversationRepository"
        private const val PAGE_SIZE = 20
        private const val INITIAL_LOAD_SIZE = 40
        const val RETENTION_TTL_MILLIS: Long = 24L * 60 * 60 * 1000
        private const val SQL_IN_CHUNK = 500
        private const val MAX_PERSISTED_BASELINES = 8
        private const val NODE_BATCH_ROWS = 64
        private const val NODE_BATCH_CHARS = 512 * 1024
    }

    // 会话关闭后只保留增量写入和日志回收所需的信息，不让基线持有整棵消息树。
    private data class PersistedNodeSig(
        val nodeIndex: Int,
        val selectIndex: Int,
        val messages: WeakReference<List<UIMessage>>,
        val codemodeLogs: Set<String>,
    ) {
        constructor(
            nodeIndex: Int,
            selectIndex: Int,
            messages: List<UIMessage>,
            stored: List<UIMessage> = messages,
        ) : this(
            nodeIndex, selectIndex, WeakReference(messages),
            if (stored.any { it.hasPart<UIMessagePart.Tool>() }) {
                CodemodeRunLogStore.extractFileNamesFromMessages(stored).ifEmpty { emptySet() }
            } else emptySet(),
        )
    }

    private data class PersistedConversationBaseline(
        val generation: Long,
        val revision: Long,
        val replyEpoch: Long,
        val ftsEpoch: Long,
        val nodes: Map<String, PersistedNodeSig>,
        val ftsByNode: Map<String, Map<String, PersistedFtsEntry>>?,
    )

    private data class BaselineReadProbe(
        val seq: Long,
        val hadInFlight: Boolean,
        val cached: PersistedConversationBaseline?,
        val ftsEpoch: Long,
    )

    private sealed interface FtsWritePlan {
        data class NewConversation(
            val conversation: Conversation,
            val expectedFtsEpoch: Long,
        ) : FtsWritePlan

        data class FullReconcile(
            val conversation: Conversation,
        ) : FtsWritePlan

        data class Delta(
            val conversationId: String,
            val changedNodes: List<MessageNode>,
            val removedNodeIds: Collection<String>,
            val cachedFtsByNode: Map<String, Map<String, PersistedFtsEntry>>?,
            val cachedFtsEpoch: Long,
            val validNodeIds: Set<String>?,
            val dirty: Boolean,
        ) : FtsWritePlan
    }

    internal val chatSends by lazy { ChatSendStore(database) }
    private val workLedger by lazy { WorkLedger(database) }
    private val baselineLock = Any()
    private var mutationSeq: Long = 0L
    private var lastGlobalClearSeq: Long = 0L
    private val lastWriteSeq = HashMap<String, Long>()
    private val inFlightWrites = HashMap<String, Int>()
    private val persistedBaselines = object : LinkedHashMap<String, PersistedConversationBaseline>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, PersistedConversationBaseline>?,
        ): Boolean = size > MAX_PERSISTED_BASELINES
    }

    fun clearBaselines() {
        database.ftsRebuildRuntime.bumpBaselineEpoch()
        synchronized(baselineLock) {
            val seq = ++mutationSeq
            lastGlobalClearSeq = seq
            persistedBaselines.clear()
        }
    }

    internal fun hasCachedBaselineForTest(conversationId: Uuid): Boolean =
        synchronized(baselineLock) { conversationId.toString() in persistedBaselines }

    internal fun cachedBaselineCountForTest(): Int =
        synchronized(baselineLock) { persistedBaselines.size }

    private fun beginBaselineWrite(conversationId: String): Pair<PersistedConversationBaseline?, Long> =
        synchronized(baselineLock) {
            val seq = ++mutationSeq
            lastWriteSeq[conversationId] = seq
            inFlightWrites[conversationId] = (inFlightWrites[conversationId] ?: 0) + 1
            persistedBaselines.remove(conversationId) to seq
        }

    private fun finishBaselineWrite(
        conversationId: String,
        mySeq: Long,
        committed: Boolean,
        nextBaseline: PersistedConversationBaseline?,
    ) {
        val inOuterTx = database.inTransaction()
        val runtime = database.ftsRebuildRuntime
        val currentFtsEpoch = runtime.baselineEpoch()
        val rebuildRunning = runtime.isRunning()
        synchronized(baselineLock) {
            val remaining = (inFlightWrites[conversationId] ?: 1) - 1
            if (remaining <= 0) {
                inFlightWrites.remove(conversationId)
            } else {
                inFlightWrites[conversationId] = remaining
            }
            if (
                committed &&
                !inOuterTx &&
                nextBaseline != null &&
                mySeq > lastGlobalClearSeq &&
                lastWriteSeq[conversationId] == mySeq
            ) {
                val safeBaseline = if (
                    nextBaseline.ftsByNode != null &&
                    (rebuildRunning || nextBaseline.ftsEpoch != currentFtsEpoch)
                ) {
                    nextBaseline.copy(ftsByNode = null, ftsEpoch = currentFtsEpoch)
                } else {
                    nextBaseline
                }
                persistedBaselines[conversationId] = safeBaseline
            }
        }
    }

    private val _deletedConversationIds = kotlinx.coroutines.flow.MutableSharedFlow<Uuid>(
        extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    /** 会话删除事件（全部删除入口都经 [deleteConversation]）；claudelife 据此停止该会话保活。 */
    val deletedConversationIds: kotlinx.coroutines.flow.SharedFlow<Uuid> = _deletedConversationIds

    // 加载节点时跳页（SQLiteBlobTooBig/IllegalState）的会话：
    // 其 message_nodes 已不完整，落库时禁止删节点重插，避免覆盖未读到的数据。
    private val dirtyConversationIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // dirty 会话已持久化节点的签名基线（nodeId -> 内容摘要及选版）：
    // 增量写回只 upsert 签名变化/新出现的节点，不重排、不删除。
    private val dirtyNodeSignatures = ConcurrentHashMap<String, Map<String, String>>()

    private fun nodeSignature(node: MessageNode): String =
        CliPrompts.hash(JsonInstant.encodeToString(node.messages)) + "#" + node.selectIndex

    /** dirty 会话判断（ChatService 命令层 BUSY/只读裁决用）。 */
    fun isDirtyConversation(conversationId: Uuid): Boolean =
        conversationId.toString() in dirtyConversationIds

    // Check all candidates, not only the selected branch. Only decode rows containing the serialized state.
    internal suspend fun hasStoredPendingApprovals(id: Uuid): Boolean =
        messageNodeDAO.findOriginalNodesContaining(id.toString(), "\"pending\"").any { node ->
            decodeStoredMessages(node.messages).any { message ->
                message.parts.any { it is UIMessagePart.Tool && it.isPending }
            }
        }

    // 每批只限制暂存的 JSON，所有批次仍在调用者的同一个事务中。
    private class NodeBatch(private val insert: suspend (List<MessageNodeEntity>) -> Unit) {
        private val rows = ArrayList<MessageNodeEntity>()
        private var chars = 0

        suspend fun add(row: MessageNodeEntity) {
            rows.add(row)
            chars += row.messages.length
            if (rows.size >= NODE_BATCH_ROWS || chars >= NODE_BATCH_CHARS) flush()
        }

        suspend fun flush() {
            if (rows.isEmpty()) return
            insert(rows)
            rows.clear()
            chars = 0
        }
    }

    /** 当前内存态对应的持久版本断言（调用方在事务外读取一次即可）。 */
    suspend fun currentVersion(conversationId: Uuid): ConversationVersion? =
        conversationDAO.getConversationByIdIncludingDeleted(conversationId.toString())?.let {
            ConversationVersion(epoch = 0, generation = it.generation, revision = it.revision)
        }

    /** 活跃（未软删除）会话的轻量行，按 id 批量查；分批避开 SQLite 999 个参数的上限。 */
    suspend fun getActiveConversationSummaries(ids: Collection<String>): Map<String, LightConversationEntity> =
        ids.distinct().chunked(SQL_IN_CHUNK).flatMap { conversationDAO.getLightConversationsByIds(it) }
            .associateBy { it.id }

    /** [nodeIds] 中仍持久存在于该会话的节点 id。 */
    suspend fun existingNodeIds(conversationId: String, nodeIds: Collection<String>): Set<String> =
        nodeIds.distinct().chunked(SQL_IN_CHUNK)
            .flatMapTo(HashSet()) { messageNodeDAO.getExistingNodeIds(conversationId, it) }

    private suspend fun writeReceipt(
        operationId: String,
        conversationId: String,
        phase: String,
        before: String = "",
        after: String = "",
        errorCode: String = "",
        domain: String = "ROOM_CONVERSATION",
    ) {
        if (operationId.isBlank()) return
        val now = System.currentTimeMillis()
        database.operationReceiptDao().upsert(
            OperationReceiptEntity(
                operationId = operationId,
                domain = domain,
                objectKey = "conversation:$conversationId",
                phase = phase,
                beforeToken = before,
                afterToken = after,
                errorCode = errorCode,
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    @kotlinx.serialization.Serializable
    internal data class WorkspaceBinding(
        val bindingId: String,
        val workspaceId: Uuid?,
        @kotlinx.serialization.Transient val pendingSource: Boolean = false,
        val protectCwd: Boolean = false,
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
        val extraWorkspaceIds: List<Uuid> = emptyList(),
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
        val locked: Boolean = false,
    )

    internal suspend fun workspaceBinding(chat: Conversation): WorkspaceBinding? {
        val receipt = database.operationReceiptDao().get("workspace-binding:${chat.id}") ?: return null
        if (receipt.domain != "WORKSPACE_BINDING" || receipt.beforeToken != "${chat.assistantId}:${chat.generation}") return null
        return JsonInstant.decodeFromString<WorkspaceBinding>(receipt.afterToken)
            .copy(pendingSource = receipt.phase == "PENDING_SOURCE")
    }

    internal suspend fun workspaceSelectionReceipt(conversationId: Uuid, operation: Uuid): OperationReceiptEntity? =
        database.operationReceiptDao().get("workspace-selection:$conversationId:$operation")
            ?.takeIf { it.domain == "WORKSPACE_SELECTION" }

    private suspend fun writeWorkspaceBinding(id: String, assistant: Uuid, generation: Long, binding: WorkspaceBinding) {
        writeReceipt(
            "workspace-binding:$id", id, if (binding.pendingSource) "PENDING_SOURCE" else "CURRENT",
            before = "$assistant:$generation", after = JsonInstant.encodeToString(binding), domain = "WORKSPACE_BINDING",
        )
    }

    private suspend fun adoptWorkspaceBinding(
        id: String,
        assistantId: Uuid,
        generation: Long,
        conversation: Conversation? = null,
    ) {
        val settings = settingsFlow?.value?.takeUnless { it.init } ?: return
        if (conversation != null) {
            if (conversation.isWorkspaceSelectionCorrupted) return
            val target = conversation.workspaceTarget(settings) ?: return
            writeWorkspaceBinding(
                id,
                assistantId,
                generation,
                WorkspaceBinding(
                    bindingId = target.bindingId,
                    workspaceId = target.workspaceId,
                    extraWorkspaceIds = target.extraWorkspaceIds,
                    locked = target.locked,
                ),
            )
            return
        }
        val storedRow = conversationDAO.getConversationById(id)
        when (val selection = decodeWorkspaceSelectionColumn(storedRow?.workspaceSelection)) {
            is ChatWorkspaceSelection.Corrupted -> return
            is ChatWorkspaceSelection.Locked -> {
                val ids = selection.ids.distinct()
                writeWorkspaceBinding(
                    id,
                    assistantId,
                    generation,
                    WorkspaceBinding(
                        bindingId = "lock:${selection.changeId}",
                        workspaceId = ids.firstOrNull(),
                        extraWorkspaceIds = ids.drop(1),
                        locked = true,
                    ),
                )
            }
            is ChatWorkspaceSelection.Unlocked -> {
                val assistant = settings.getAssistantById(assistantId) ?: return
                val ids = assistant.workspaceIds
                val assistantBinding = settings.workspaceBinding(assistantId)
                val bindingId = if (selection.changeId == null) assistantBinding else "unlock:${selection.changeId}:$assistantBinding"
                writeWorkspaceBinding(
                    id,
                    assistantId,
                    generation,
                    WorkspaceBinding(
                        bindingId = bindingId,
                        workspaceId = ids.firstOrNull(),
                        extraWorkspaceIds = ids.drop(1),
                        locked = false,
                    ),
                )
            }
        }
    }

    /** 首发前原子物化带会话锁的空会话，连同绑定回执与幂等操作回执一次提交。 */
    internal suspend fun insertConversationWithWorkspaceBinding(
        conversation: Conversation,
        binding: WorkspaceBinding,
        operationKey: String? = null,
        requestFingerprint: String = "",
        committedTargetJson: String = "",
    ): ConversationVersion = database.withTransaction {
        val id = conversation.id.toString()
        if (conversationDAO.existsByIdIncludingDeleted(id)) {
            throw MutationConflictException("Conversation $id already exists")
        }
        val entity = conversationToConversationEntity(conversation).copy(
            revision = 1L,
            generation = conversation.generation,
        )
        conversationDAO.insert(entity)
        writeWorkspaceBinding(id, conversation.assistantId, conversation.generation, binding)
        if (operationKey != null) {
            writeReceipt(
                operationId = operationKey,
                conversationId = id,
                phase = "APPLIED",
                before = requestFingerprint,
                after = committedTargetJson,
                domain = "WORKSPACE_SELECTION",
            )
        }
        ConversationVersion(0, conversation.generation, 1L)
    }

    internal suspend fun commitWorkspaceBinding(
        current: Conversation,
        next: Conversation,
        bindingId: String,
        workspaceId: Uuid?,
        pendingSource: Boolean = false,
        protectCwd: Boolean = false,
        freezeUnwrittenSends: Boolean = false,
        extraWorkspaceIds: List<Uuid> = emptyList(),
        locked: Boolean = next.isWorkspaceLocked,
        operationKey: String? = null,
        requestFingerprint: String = "",
        committedTargetJson: String = "",
    ): ConversationVersion = database.withTransaction {
        val id = current.id.toString()
        val assistant = current.assistantId.toString()
        val cliChanged = current.cliSession != next.cliSession
        val selectionChanged = current.workspaceSelection != next.workspaceSelection
        val changed = cliChanged || selectionChanged ||
            current.workspaceCwd != next.workspaceCwd || current.workspaceCwdScoped != next.workspaceCwdScoped
        val revision = if (changed) current.revision + 1 else current.revision
        val matched = if (changed) {
            // Only these columns belong to the binding. A partial chat load must never rewrite message data.
            val values = ContentValues(5).apply {
                put("workspace_cwd", next.workspaceCwd.orEmpty())
                put("workspace_cwd_scoped", next.workspaceCwdScoped)
                if (cliChanged) put("cli_session", next.cliSession?.let { JsonInstant.encodeToString(it) }.orEmpty())
                if (selectionChanged) {
                    val encoded = encodeWorkspaceSelectionColumn(next.workspaceSelection)
                    if (encoded == null) putNull("workspace_selection") else put("workspace_selection", encoded)
                }
                put("revision", revision)
            }
            database.openHelper.writableDatabase.update(
                "conversationentity", SQLiteDatabase.CONFLICT_ABORT, values,
                "id=? AND assistant_id=? AND generation=? AND revision=? AND reply_epoch=? AND deleted_at IS NULL",
                arrayOf<Any>(id, assistant, current.generation, current.revision, current.replyEpoch),
            ) == 1
        } else {
            val row = conversationDAO.getLightConversationsByIds(listOf(id)).singleOrNull()
            row?.assistantId == assistant && row.generation == current.generation && row.revision == current.revision
        }
        if (!matched) throw MutationConflictException("Conversation $id changed or was deleted")
        writeWorkspaceBinding(
            id, current.assistantId, current.generation,
            WorkspaceBinding(bindingId, workspaceId, pendingSource, protectCwd, extraWorkspaceIds, locked),
        )
        if (operationKey != null) {
            writeReceipt(
                operationId = operationKey,
                conversationId = id,
                phase = "APPLIED",
                before = requestFingerprint,
                after = committedTargetJson,
                domain = "WORKSPACE_SELECTION",
            )
        }
        if (freezeUnwrittenSends) {
            for (row in database.operationReceiptDao().inputs(id)) {
                if (row.phase !in listOf("QUEUED", "PREPARING", "HELD", "EDITING", "ATTACHED")) continue
                val target = JsonInstant.decodeFromString<ChatSendStore.Target>(row.target)
                val prior = target.workspace
                if (prior?.assistantId == current.assistantId && prior.generation == current.generation &&
                    prior.bindingId == bindingId && prior.workspaceId == workspaceId &&
                    prior.extraWorkspaceIds == extraWorkspaceIds && prior.locked == locked &&
                    prior.workspaceCwd == next.workspaceCwd && prior.workspaceCwdScoped == next.workspaceCwdScoped
                ) continue
                chatSends.hold(current.id, target, "WORKSPACE_CHANGED")
            }
        }
        ConversationVersion(0, current.generation, revision)
    }

    /**
     * 在同一 Room 事务内删除工作区行并清理全部引用该工作区的闭锁会话（含软删除行），
     * 防止回收站撤销删除复活已删工作区引用。
     */
    internal suspend fun deleteWorkspaceAndCleanLockedConversations(
        workspaceId: String,
    ): Pair<Int, List<LockedWorkspaceMutation>> = database.withTransaction {
        val deletedRows = database.workspaceDao().deleteById(workspaceId)
        if (deletedRows <= 0) return@withTransaction 0 to emptyList()
        val removedUuid = Uuid.parseOrNull(workspaceId) ?: return@withTransaction deletedRows to emptyList()
        val remainingById = database.workspaceDao().getAll().associateBy { it.id }
        val mutations = mutableListOf<LockedWorkspaceMutation>()
        for (row in conversationDAO.listWorkspaceSelectionRowsIncludingDeleted()) {
            val selection = decodeWorkspaceSelectionColumn(row.workspaceSelection)
            if (selection !is ChatWorkspaceSelection.Locked || removedUuid !in selection.ids) continue
            val nextIds = selection.ids.filterNot { it == removedUuid }
            val primaryChanged = selection.ids.firstOrNull() != nextIds.firstOrNull()
            val nextPrimary = nextIds.firstOrNull()
            val nextExtras = if (nextIds.size > 1) nextIds.drop(1) else emptyList()
            val nextSelection = ChatWorkspaceSelection.Locked(Uuid.random(), nextIds)
            val nextBindingId = "lock:${nextSelection.changeId}"
            val nextCwd = if (primaryChanged) null else row.workspaceCwd.ifEmpty { null }
            val nextScoped = if (primaryChanged) true else row.workspaceCwdScoped
            val nextCli = if (primaryChanged) {
                val full = conversationDAO.getConversationByIdIncludingDeleted(row.id)
                val oldCli = full?.cliSession?.ifEmpty { null }?.let {
                    runCatching { JsonInstant.decodeFromString<ConversationCliSession>(it) }.getOrNull()
                }
                val nextPrimaryRemote = nextPrimary?.let { remainingById[it.toString()]?.remoteEnabled == true } == true
                resolveLockedCliAfterPrimaryChange(oldCli, nextPrimary, nextPrimaryRemote)
            } else null
            val nextRevision = row.revision + 1
            val values = ContentValues(5).apply {
                put("workspace_selection", encodeWorkspaceSelectionColumn(nextSelection))
                if (primaryChanged) {
                    put("workspace_cwd", "")
                    put("workspace_cwd_scoped", true)
                    put("cli_session", nextCli?.let { JsonInstant.encodeToString(it) }.orEmpty())
                }
                put("revision", nextRevision)
            }
            val updated = database.openHelper.writableDatabase.update(
                "conversationentity",
                SQLiteDatabase.CONFLICT_ABORT,
                values,
                "id=? AND revision=?",
                arrayOf<Any>(row.id, row.revision),
            )
            if (updated != 1) continue
            val chatId = Uuid.parse(row.id)
            if (row.deletedAt == null) {
                writeWorkspaceBinding(
                    row.id,
                    Uuid.parse(row.assistantId),
                    row.generation,
                    WorkspaceBinding(
                        bindingId = nextBindingId,
                        workspaceId = nextPrimary,
                        extraWorkspaceIds = nextExtras,
                        locked = true,
                    ),
                )
                freezeActiveInputsForWorkspaceChange(chatId, row.id)
            }
            mutations += LockedWorkspaceMutation(
                conversationId = chatId,
                primaryChanged = primaryChanged,
                nextSelection = nextSelection,
                nextWorkspaceCwd = nextCwd,
                nextWorkspaceCwdScoped = nextScoped,
                nextCliSession = nextCli,
                nextRevision = nextRevision,
                isActiveRow = row.deletedAt == null,
            )
        }
        deletedRows to mutations
    }

    /**
     * SSH 转本地提交 `remoteEnabled = false` 后，在同一 Room 事务内规范化全部闭锁会话（含软删除行）：
     * - 已有本地主区时保留原主区并移除重复本地的附加绑定；
     * - 无本地主区时将转为本地的工作区置首并视主区变化清 cwd / 分离 CLI。
     */
    internal suspend fun normalizeLockedConversationsAfterLocalConversion(
        convertedWorkspaceId: String,
    ): List<LockedWorkspaceMutation> = database.withTransaction {
        val convertedUuid = Uuid.parseOrNull(convertedWorkspaceId) ?: return@withTransaction emptyList()
        val allById = database.workspaceDao().getAll().associateBy { it.id }
        val mutations = mutableListOf<LockedWorkspaceMutation>()
        for (row in conversationDAO.listWorkspaceSelectionRowsIncludingDeleted()) {
            val selection = decodeWorkspaceSelectionColumn(row.workspaceSelection)
            if (selection !is ChatWorkspaceSelection.Locked || convertedUuid !in selection.ids) continue
            val normalized = normalizeWorkspaceIdsWithReport(selection.ids, allById, preserveUnknown = true)
            if (normalized.ids == selection.ids) continue
            val primaryChanged = selection.ids.firstOrNull() != normalized.ids.firstOrNull()
            val nextPrimary = normalized.ids.firstOrNull()
            val nextExtras = if (normalized.ids.size > 1) normalized.ids.drop(1) else emptyList()
            val nextSelection = ChatWorkspaceSelection.Locked(Uuid.random(), normalized.ids)
            val nextBindingId = "lock:${nextSelection.changeId}"
            val nextCwd = if (primaryChanged) null else row.workspaceCwd.ifEmpty { null }
            val nextScoped = if (primaryChanged) true else row.workspaceCwdScoped
            val nextCli = if (primaryChanged) {
                val full = conversationDAO.getConversationByIdIncludingDeleted(row.id)
                val oldCli = full?.cliSession?.ifEmpty { null }?.let {
                    runCatching { JsonInstant.decodeFromString<ConversationCliSession>(it) }.getOrNull()
                }
                val nextPrimaryRemote = nextPrimary?.let { allById[it.toString()]?.remoteEnabled == true } == true
                resolveLockedCliAfterPrimaryChange(oldCli, nextPrimary, nextPrimaryRemote)
            } else null
            val nextRevision = row.revision + 1
            val values = ContentValues(5).apply {
                put("workspace_selection", encodeWorkspaceSelectionColumn(nextSelection))
                if (primaryChanged) {
                    put("workspace_cwd", "")
                    put("workspace_cwd_scoped", true)
                    put("cli_session", nextCli?.let { JsonInstant.encodeToString(it) }.orEmpty())
                }
                put("revision", nextRevision)
            }
            val updated = database.openHelper.writableDatabase.update(
                "conversationentity",
                SQLiteDatabase.CONFLICT_ABORT,
                values,
                "id=? AND revision=?",
                arrayOf<Any>(row.id, row.revision),
            )
            if (updated != 1) continue
            val chatId = Uuid.parse(row.id)
            if (row.deletedAt == null) {
                writeWorkspaceBinding(
                    row.id,
                    Uuid.parse(row.assistantId),
                    row.generation,
                    WorkspaceBinding(
                        bindingId = nextBindingId,
                        workspaceId = nextPrimary,
                        extraWorkspaceIds = nextExtras,
                        locked = true,
                    ),
                )
                freezeActiveInputsForWorkspaceChange(chatId, row.id)
            }
            mutations += LockedWorkspaceMutation(
                conversationId = chatId,
                primaryChanged = primaryChanged,
                nextSelection = nextSelection,
                nextWorkspaceCwd = nextCwd,
                nextWorkspaceCwdScoped = nextScoped,
                nextCliSession = nextCli,
                nextRevision = nextRevision,
                isActiveRow = row.deletedAt == null,
                removedExtraLocalIds = normalized.removedExtraLocalIds,
            )
        }
        mutations
    }

    private fun resolveLockedCliAfterPrimaryChange(
        current: ConversationCliSession?,
        nextPrimary: Uuid?,
        nextPrimaryRemote: Boolean,
    ): ConversationCliSession? = when {
        current == null -> null
        current.isFreehandAgy -> null
        nextPrimary == null || nextPrimaryRemote -> null
        current.agentId == CliAgent.AGY -> current.detachedForWorkspaceChange()
        else -> current.reset()
    }

    private suspend fun freezeActiveInputsForWorkspaceChange(chatId: Uuid, id: String) {
        for (input in database.operationReceiptDao().inputs(id)) {
            if (input.phase !in listOf("QUEUED", "PREPARING", "HELD", "EDITING", "ATTACHED")) continue
            val target = JsonInstant.decodeFromString<ChatSendStore.Target>(input.target)
            chatSends.hold(chatId, target, "WORKSPACE_CHANGED")
        }
    }

    /**
     * 为「将被移除引用」的附件登记持久保留租约。
     * 由调用方在**同一个 Room 事务**里调用，保证与会话行/节点写原子提交；
     * 文件实际删除由 [retentionSweep] 在到期且复查无引用后进行。
     */
    fun retentionEntries(
        conversationId: String,
        relativePaths: Collection<String>,
        sourceUrls: Map<String, String> = emptyMap(),
        reason: String,
        ttlMillis: Long,
        now: Long = System.currentTimeMillis(),
    ): List<AttachmentRetentionEntity> = relativePaths.distinct().map { rel ->
        AttachmentRetentionEntity(
            relativePath = rel,
            conversationId = conversationId,
            sourceUrl = sourceUrls[rel] ?: "",
            reason = reason,
            createdAt = now,
            expiresAt = now + ttlMillis,
        )
    }

    /** 事务内写保留租约行（供 Repository 内部事务复用）。 */
    private suspend fun writeRetentionSync(entries: List<AttachmentRetentionEntity>) {
        if (entries.isNotEmpty()) database.attachmentRetentionDao().upsertAll(entries)
    }

    /** 过期保留项：只返回复查后仍无引用的路径，由调用方删盘后再 [releaseRetention]。 */
    suspend fun retentionSweep(
        now: Long = System.currentTimeMillis(),
        isStillReferenced: suspend (AttachmentRetentionEntity) -> Boolean,
    ): List<AttachmentRetentionEntity> {
        val dao = database.attachmentRetentionDao()
        val expired = dao.expired(now)
        val releasable = mutableListOf<AttachmentRetentionEntity>()
        for (entry in expired) {
            val referenced = try {
                isStillReferenced(entry)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // 引用复查失败按受保护处理（fail-closed，不删）。
                Log.w(TAG, "retentionSweep: reference check failed for ${entry.relativePath}", e)
                true
            }
            if (!referenced) releasable += entry
        }
        return releasable
    }

    suspend fun releaseRetention(relativePath: String) {
        database.attachmentRetentionDao().delete(relativePath)
    }

    suspend fun retainedForConversation(conversationId: Uuid): List<AttachmentRetentionEntity> =
        database.attachmentRetentionDao().listByConversation(conversationId.toString())

    /** 该相对路径当前是否仍有未过期租约（与其他保护判定的并集使用）。 */
    suspend fun isRetained(relativePath: String, now: Long = System.currentTimeMillis()): Boolean =
        database.attachmentRetentionDao().isRetained(relativePath, now)

    suspend fun getActiveRetainedPaths(nowMillis: Long = System.currentTimeMillis()): Set<String> =
        database.attachmentRetentionDao().getActiveRetainedPaths(nowMillis).toHashSet()

    suspend fun getRestoreGenerationStamp(): Long {
        val stamp = messageNodeDAO.getActiveConversationStamp()
        return (stamp.generationSum shl 32) xor (stamp.revisionSum * 31L + stamp.activeCount)
    }

    suspend fun openReceiptOperations(): List<String> =
        database.operationReceiptDao().openOperationIds()

    suspend fun hasFileReference(fileUrl: String): Boolean =
        messageNodeDAO.hasFileReference(JsonInstant.encodeToString(fileUrl)) ||
            database.operationReceiptDao().inputReferences(JsonInstant.encodeToString(fileUrl))

    /**
     * 存储清理专用的多形态引用检查（比 hasFileReference 更保守）：
     * 除 `"file://…"` 精确形态外，还查裸 URL（命中 `Tool.input`/`ServerTool`/
     * `ToolResult` 等 JSON 串里 `\"file://…\"` 的转义嵌套）、`upload/<name>` 相对路径、
     * JSON 转义斜杠 `upload\/<name>` 与特殊字符文件名的百分号编码变体。
     * 任一 needle 命中即视为有引用；只会误报保护，不会漏报导致误删。
     */
    suspend fun hasStorageFileReference(fileUrl: String, relativePath: String): Boolean {
        for (needle in storageFileReferenceNeedles(fileUrl, relativePath)) {
            if (messageNodeDAO.hasRawFileReference(needle) || database.operationReceiptDao().inputReferences(needle)) return true
        }
        val trimmedRel = relativePath.trim()
        if (trimmedRel.startsWith("upload/")) {
            return hasReferencedUploadPathInActiveRows(
                relativePath = trimmedRel,
                fetchPage = { afterRowId, limit ->
                    messageNodeDAO.getActiveUploadMessageRowsAfter(afterRowId, limit)
                },
            )
        }
        return false
    }

    /**
     * 单遍分页扫描全部活跃会话中含有 `upload/`（或转义 `upload\/`）的消息节点，
     * 提取被引用的 `upload/<name>` 集合。
     *
     * Fail-closed 铁律：
     * - 单页（limit=32）若因多行总大小超 CursorWindow 抛 [SQLiteBlobTooBigException]，
     *   自动降级 `limit=1` 逐行读取健康节点；
     * - 一旦任一活跃行本身超限无法读出或发生任何其他异常，直接向上重抛（绝不静默跳过），
     *   由批处理评估器捕获后将候选标为 `CHECK_FAILED`。
     */
    suspend fun collectReferencedUploadPaths(
        candidateRelativePaths: Collection<String> = emptyList(),
    ): Set<String> = scanActiveUploadMessageRows(
        candidateRelativePaths = candidateRelativePaths,
        fetchPage = { afterRowId, limit ->
            messageNodeDAO.getActiveUploadMessageRowsAfter(afterRowId, limit)
        },
    ) + database.operationReceiptDao().inputUploads().flatMap { JsonInstant.decodeFromString<List<String>>(it) }

    /** Metadata-only rescue scan; does not load potentially large message trees. */
    internal suspend fun ifUnusedAssistant(id: Uuid, change: suspend () -> Boolean): Boolean =
        database.withTransaction {
            if (conversationDAO.usesAssistantIncludingTrash(id.toString())) false else change()
        }

    suspend fun countConversationsByAssistant(): List<me.rerere.rikkihub.data.db.dao.ConversationAssistantCount> =
        conversationDAO.countByAssistant()

    suspend fun getRecentConversationSummaries(assistantId: Uuid, limit: Int = 10): List<Conversation> =
        conversationDAO.getRecentConversationsOfAssistant(assistantId.toString(), limit)
            .map(::conversationSummaryToConversation)

    suspend fun getConversationTitlesOfAssistant(assistantId: Uuid): Set<String> =
        conversationDAO.getTitlesOfAssistant(assistantId.toString()).toSet()

    suspend fun getFirstConversationIdOfAssistant(assistantId: Uuid): Uuid? =
        conversationDAO.getFirstConversationIdOfAssistant(assistantId.toString())
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }

    fun observeConversationInvalidationRows(assistantId: Uuid): Flow<List<ConversationInvalidationRow>> =
        conversationDAO.observeConversationInvalidationRows(assistantId.toString())

    fun getConversationsOfAssistant(assistantId: Uuid): Flow<List<Conversation>> {
        return conversationDAO
            .getConversationsOfAssistant(assistantId.toString())
            .map { list ->
                list.map { entity ->
                    conversationSummaryToConversation(entity)
                }
            }
    }

    fun getConversationsOfAssistantPaging(
        assistantId: Uuid,
        sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = {
            conversationDAO.getConversationsOfAssistantPaging(
                assistantId.toString(), sortOrder == ConversationSortOrder.CREATE_TIME,
            )
        }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getUnfiledConversationsOfAssistantPaging(
        assistantId: Uuid,
        sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = {
            conversationDAO.getUnfiledConversationsOfAssistantPaging(
                assistantId = assistantId.toString(),
                sortByCreateTime = sortOrder == ConversationSortOrder.CREATE_TIME,
            )
        }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getConversationsOfFolderPaging(
        folderId: Uuid,
        sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = {
            conversationDAO.getConversationsOfFolderPaging(
                folderId = folderId.toString(),
                sortByCreateTime = sortOrder == ConversationSortOrder.CREATE_TIME,
            )
        }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getHomeConversationsPaging(
        searchText: String = "",
        sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = {
            conversationDAO.homePaging(
                text = searchText,
                sortByCreateTime = sortOrder == ConversationSortOrder.CREATE_TIME,
            )
        }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    suspend fun getLatestActivePreviewRows(
        conversationIds: List<Uuid>,
        limitPerConversation: Int = 8,
    ): Map<Uuid, List<MessageNodeDAO.NodeRow>> {
        if (conversationIds.isEmpty()) return emptyMap()
        val raw = messageNodeDAO.latestActiveNodeRowsByConversations(
            conversationIds = conversationIds.map { it.toString() },
            limitPerConversation = limitPerConversation,
        )
        return buildMap(raw.size) {
            for ((id, rows) in raw) {
                Uuid.parseOrNull(id)?.let { put(it, rows) }
            }
        }
    }

    suspend fun getConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.getConversationsOfAssistantPaging(assistantId.toString())
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun searchConversationsOfAssistantPage(
        assistantId: Uuid,
        titleKeyword: String,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.searchConversationsOfAssistantPaging(
            assistantId = assistantId.toString(),
            searchText = titleKeyword
        )
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun getUnfiledConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString(), sortByCreateTime = false),
        offset,
        limit,
    )

    suspend fun getConversationsOfFolderPage(
        folderId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getConversationsOfFolderPaging(folderId.toString(), sortByCreateTime = false),
        offset,
        limit,
    )

    private suspend fun loadConversationPage(
        pagingSource: PagingSource<Int, LightConversationEntity>,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun getConversationById(uuid: Uuid, seedBaseline: Boolean = true): Conversation? =
        readConversation(uuid.toString(), seedBaseline = seedBaseline)

    suspend fun existsConversationById(uuid: Uuid): Boolean {
        return conversationDAO.existsById(uuid.toString())
    }

    suspend fun countConversations(): Int {
        return conversationDAO.countAll()
    }

    /** Returns the durable version after the write (callers holding memory state must adopt it). */
    suspend fun insertConversation(
        conversation: Conversation,
        expectedExisting: Boolean? = null,
        onTransactionCommit: (suspend () -> Unit)? = null,
    ): ConversationVersion =
        ConversationVersion(
            0,
            conversation.generation,
            persistConversation(
                conversation,
                expectedExisting = expectedExisting,
                onTransactionCommit = onTransactionCommit,
            ).revision,
        )

    internal suspend fun insertConversationReturning(
        conversation: Conversation,
        expectedExisting: Boolean? = false,
        onTransactionCommit: (suspend () -> Unit)? = null,
    ): Conversation = persistConversation(
        conversation,
        expectedExisting = expectedExisting,
        onTransactionCommit = onTransactionCommit,
    )

    /** Returns the durable version after the write (callers holding memory state must adopt it). */
    suspend fun updateConversation(
        conversation: Conversation,
        deletedMessageIds: Set<Uuid> = emptySet(),
        retainedFiles: List<AttachmentRetentionEntity> = emptyList(),
        agyOperations: Map<Uuid, Uuid> = emptyMap(),
        freezeUnwrittenSends: Boolean = false,
        invalidatedAttachedIds: Set<Uuid> = emptySet(),
        cancelConflictingAttached: Boolean = false,
    ): ConversationVersion =
        ConversationVersion(0, conversation.generation, persistConversation(
            conversation,
            deletedMessageIds = deletedMessageIds,
            retainedFiles = retainedFiles,
            agyOperations = agyOperations,
            freezeUnwrittenSends = freezeUnwrittenSends,
            invalidatedAttachedIds = invalidatedAttachedIds,
            cancelConflictingAttached = cancelConflictingAttached,
        ).revision)

    internal suspend fun updateConversationWithSend(
        conversation: Conversation,
        deletedMessageIds: Set<Uuid> = emptySet(),
        retainedFiles: List<AttachmentRetentionEntity> = emptyList(),
        agyOperations: Map<Uuid, Uuid> = emptyMap(),
        confirmedSend: ChatSendStore.Confirmation? = null,
        freezeUnwrittenSends: Boolean = false,
        invalidatedAttachedIds: Set<Uuid> = emptySet(),
        cancelConflictingAttached: Boolean = false,
        replyPlan: ReplyPlan? = null,
        deletion: Deletion? = null,
        undo: Deletion? = null,
        expectedExisting: Boolean? = null,
        onTransactionCommit: (suspend () -> Unit)? = null,
    ): ConversationVersion =
        ConversationVersion(0, conversation.generation, persistConversation(
            conversation,
            deletedMessageIds = deletedMessageIds,
            retainedFiles = retainedFiles,
            agyOperations = agyOperations,
            confirmedSend = confirmedSend,
            freezeUnwrittenSends = freezeUnwrittenSends,
            invalidatedAttachedIds = invalidatedAttachedIds,
            cancelConflictingAttached = cancelConflictingAttached,
            expectedExisting = expectedExisting,
            history = when {
                replyPlan != null -> HistoryWrite.Reply(replyPlan, checkpoint = true)
                deletion != null || undo != null -> HistoryWrite.Edit(deletion, undo)
                else -> null
            },
            onTransactionCommit = onTransactionCommit,
        ).revision)

    internal suspend fun updateConversationWithSendReturning(
        conversation: Conversation,
        deletedMessageIds: Set<Uuid> = emptySet(),
        retainedFiles: List<AttachmentRetentionEntity> = emptyList(),
        agyOperations: Map<Uuid, Uuid> = emptyMap(),
        confirmedSend: ChatSendStore.Confirmation? = null,
        freezeUnwrittenSends: Boolean = false,
        invalidatedAttachedIds: Set<Uuid> = emptySet(),
        cancelConflictingAttached: Boolean = false,
        replyPlan: ReplyPlan? = null,
        deletion: Deletion? = null,
        undo: Deletion? = null,
        expectedExisting: Boolean? = null,
        onTransactionCommit: (suspend () -> Unit)? = null,
    ): Conversation = persistConversation(
        conversation,
        deletedMessageIds = deletedMessageIds,
        retainedFiles = retainedFiles,
        agyOperations = agyOperations,
        confirmedSend = confirmedSend,
        freezeUnwrittenSends = freezeUnwrittenSends,
        invalidatedAttachedIds = invalidatedAttachedIds,
        cancelConflictingAttached = cancelConflictingAttached,
        expectedExisting = expectedExisting,
        history = when {
            replyPlan != null -> HistoryWrite.Reply(replyPlan, checkpoint = true)
            deletion != null || undo != null -> HistoryWrite.Edit(deletion, undo)
            else -> null
        },
        onTransactionCommit = onTransactionCommit,
    )

    internal suspend fun cancelAttachedAndExclude(
        conversation: Conversation,
        messageId: Uuid,
        expectedRunId: Uuid,
    ): ConversationVersion =
        ConversationVersion(0, conversation.generation, persistConversation(
            conversation,
            requireAttachedCancel = messageId to expectedRunId,
        ).revision)

    internal suspend fun attachQueuedMessage(
        chat: Conversation,
        target: ChatSendStore.Target,
        expectedExisting: Boolean? = null,
        onTransactionCommit: (suspend () -> Unit)? = null,
    ): Long =
        persistConversation(
            chat,
            queued = target,
            expectedExisting = expectedExisting,
            onTransactionCommit = onTransactionCommit,
        ).revision

    internal suspend fun commitRecoveredAgyTurn(chat: Conversation, pending: AgyPendingTurn): ConversationVersion =
        ConversationVersion(0, chat.generation, persistConversation(chat, agyOperations = pending.operations, recovered = pending).revision)

    internal suspend fun insertFork(
        sourceId: Uuid,
        sourceVersion: ConversationVersion,
        child: Conversation,
        receipt: OperationReceiptEntity,
        writeRelated: suspend () -> Unit,
    ): ConversationVersion {
        val created = persistConversation(child.copy(replyEpoch = 0, replyAnchorIds = emptySet())) {
            val parent = conversationDAO.getConversationById(sourceId.toString()) ?: replyConflict()
            if (parent.revision != sourceVersion.revision || parent.generation != sourceVersion.generation ||
                parent.assistantId != child.assistantId.toString() || receipt.domain != "CHAT_FORK" ||
                receipt.objectKey != "conversation:${child.id}" || !receipt.operationId.startsWith("fork:$sourceId:") ||
                database.operationReceiptDao().get(receipt.operationId) != null
            ) replyConflict()
            database.operationReceiptDao().insert(receipt)
            writeRelated()
        }
        return ConversationVersion(0, created.generation, created.revision)
    }

    internal suspend fun forkReceipt(child: Uuid): OperationReceiptEntity? =
        database.operationReceiptDao().listByObject("conversation:$child").singleOrNull { it.domain == "CHAT_FORK" }

    internal suspend fun updateFork(
        chat: Conversation,
        expected: OperationReceiptEntity,
        next: OperationReceiptEntity,
    ): Conversation = database.withTransaction {
        val id = chat.id.toString()
        val row = conversationDAO.getConversationById(id) ?: replyConflict()
        val receipts = database.operationReceiptDao()
        if (row.generation != chat.generation || row.revision != chat.revision || row.replyEpoch != chat.replyEpoch ||
            row.assistantId != chat.assistantId.toString() || expected.domain != "CHAT_FORK" ||
            expected.objectKey != "conversation:$id" || next.operationId != expected.operationId ||
            next.objectKey != expected.objectKey || next.domain != expected.domain || next.beforeToken != expected.beforeToken ||
            receipts.get(expected.operationId) != expected
        ) replyConflict()
        val cli = chat.cliSession?.let { JsonInstant.encodeToString(it) }.orEmpty()
        if (conversationDAO.updateCliSessionIfCurrent(id, cli, row.revision, row.generation) != 1 ||
            receipts.advanceReceipt(expected.operationId, expected.phase, expected.afterToken,
                next.phase, next.afterToken, System.currentTimeMillis()) != 1
        ) replyConflict()
        chat.copy(revision = row.revision + 1)
    }

    internal suspend fun retainedReplySources(chatId: Uuid): Set<String> = withContext(Dispatchers.IO) {
        val kept = messageNodeDAO.tails(chatId.toString()).mapNotNullTo(hashSetOf()) {
            it.localSourceKey?.substringBefore(':')
        }
        val store = revisions ?: return@withContext kept
        // Fork receipts are keyed by the child. A child waiting for its first materialisation
        // can be the last user of an older revision of this parent.
        val pending = database.openHelper.readableDatabase.query(
            """SELECT c.id, r.operation_id, r.after_token
               FROM operation_receipts r JOIN conversationentity c ON r.object_key='conversation:' || c.id
               WHERE r.domain='CHAT_FORK' AND r.phase IN ('FORK_WAIT','FORK_CHOICE') AND r.operation_id LIKE ?""",
            arrayOf("fork:$chatId:%"),
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    add(Triple(Uuid.parse(rows.getString(0)), Uuid.parse(rows.getString(1).substringAfterLast(':')), rows.getString(2)))
                }
            }
        }
        for ((child, operation, digest) in pending) {
            val record = store.readFork(child, operation, digest) ?: continue
            val data = JsonInstant.parseToJsonElement(record) as JsonObject
            (data["revision"] as? JsonPrimitive)?.contentOrNull?.let(kept::add)
        }
        kept
    }

    private suspend fun originalNodes(chatId: Uuid, messageId: Uuid) =
        messageNodeDAO.findOriginalNodesContaining(chatId.toString(), messageId.toString()).filter { row ->
            decodeStoredMessages(row.messages).any { it.id == messageId }
        }

    internal suspend fun originalNodeId(chatId: Uuid, messageId: Uuid): Uuid? =
        originalNodes(chatId, messageId).singleOrNull()?.id?.let(Uuid::parse)

    internal suspend fun hasOriginalMessage(chatId: Uuid, messageId: Uuid): Boolean =
        originalNodes(chatId, messageId).isNotEmpty()

    internal suspend fun replyPath(chatId: Uuid, nodeId: Uuid, messageId: Uuid? = null): Conversation? =
        replyPathWithSource(chatId, nodeId, messageId)?.first

    internal suspend fun replyPathWithSource(
        chatId: Uuid, nodeId: Uuid, messageId: Uuid? = null,
    ): Pair<Conversation, String?>? = database.withTransaction {
        val chat = readConversation(chatId.toString()) ?: return@withTransaction null
        if (isDirtyConversation(chatId)) replyConflict()
        val paths = ReplyPaths.read(database, chat)
        val path = paths.locate(nodeId, messageId) ?: return@withTransaction null
        path to paths.targetKey
    }

    internal suspend fun locateReplyPath(
        chatId: Uuid, nodeId: Uuid, messageId: Uuid? = null,
    ): List<HistoryRef>? {
        val chat = replyPath(chatId, nodeId, messageId) ?: return null
        return chat.messageNodes.take(chat.messageNodes.indexOfFirst { it.id == nodeId } + 1)
            .map { HistoryRef(it.id, it.currentMessage.id) }
    }

    internal suspend fun refreshReplyPolicies(chat: Conversation) {
        database.withTransaction {
            val stored = readConversation(chat.id.toString()) ?: replyConflict()
            if (isDirtyConversation(chat.id) || stored.generation != chat.generation || stored.assistantId != chat.assistantId ||
                stored.replyEpoch != chat.replyEpoch || stored.replyPathStamp != chat.replyPathStamp
            ) replyConflict()
            messageNodeDAO.refreshReplyPolicies(stored)
        }
    }

    private suspend fun ReplyTurnEntity.point(): ReplyPoint? {
        val chat = conversationDAO.getConversationById(conversationId) ?: return null
        if (generation != chat.generation || targetStamp.substringAfter(':').substringBefore(':') != chat.assistantId) return null
        return ReplyPoint(
            Uuid.parse(conversationId), generation, replyEpoch, Uuid.parse(chat.assistantId),
            Uuid.parse(questionNodeId), Uuid.parse(questionId), Uuid.parse(anchorNodeId),
            Uuid.parse(fromAnswerId), Uuid.parse(replyId), pathStamp,
        )
    }

    internal suspend fun replyPoint(chatId: Uuid, operation: Uuid): ReplyPoint? = database.withTransaction {
        val id = chatId.toString()
        val owner = database.operationReceiptDao().get("agy:$id:$operation")
            ?.takeIf { it.phase == "JOINED" }?.afterToken?.substringAfterLast(':') ?: operation.toString()
        messageNodeDAO.turn(id, owner)?.point()
    }

    internal suspend fun replyPointForAnswer(chatId: Uuid, replyId: Uuid): ReplyPoint? = database.withTransaction {
        val id = chatId.toString()
        val turns = messageNodeDAO.turnsForReply(id, replyId.toString())
        if (turns.isNotEmpty()) return@withTransaction turns.singleOrNull()?.point()

        // Older receipts have no anchor. Accept only the intact, still selected original pair.
        val chat = readConversation(id) ?: return@withTransaction null
        val encoded = chat.cliSession?.agyPendingTurn ?: return@withTransaction null
        val pending = JsonInstant.decodeFromString<AgyPendingTurn>(encoded)
        if (pending.reply != replyId) return@withTransaction null
        legacyReplyPoint(chat, pending)
    }

    private suspend fun legacyReplyPoint(chat: Conversation, pending: AgyPendingTurn): ReplyPoint? {
        if (pending.workDelivery || pending.stoppedByUser || chat.replyEpoch != 0L || isDirtyConversation(chat.id) ||
            pending.originalHistory != CliPrompts.historyFingerprint(chat.currentMessages)
        ) return null
        val position = chat.messageNodes.indices.singleOrNull {
            chat.messageNodes[it].currentMessage.id == pending.question
        } ?: return null
        val question = chat.messageNodes[position]
        val anchor = chat.messageNodes.drop(position + 1).firstOrNull { node ->
            val message = node.currentMessage
            !message.isSynthetic && !message.isContextCheckpoint && !message.isNoticeOnly() && !chat.isAgyLocalCommand(message.id)
        } ?: return null
        if (anchor.currentMessage.role != MessageRole.ASSISTANT ||
            chat.agyQuestion(anchor.currentMessage)?.id != pending.question
        ) return null
        if (chat.getMessageNodeByMessageId(pending.reply) != null) {
            // DB62 stored a tool checkpoint on the original node without selecting it.
            val partial = anchor.messages.singleOrNull { it.id == pending.reply } ?: return null
            if (anchor.id in chat.replyAnchorIds || anchor.currentMessage.id == partial.id ||
                partial.role != MessageRole.ASSISTANT || partial.stopped != null || partial.cliHistoryStatus != "uncertain" ||
                chat.messageNodes.any { it.id != anchor.id && it.messages.any { message -> message.id == pending.reply } } ||
                pending.attemptId.isNullOrBlank()
            ) return null
            val (operation, clicked) = pending.operations.entries.singleOrNull() ?: return null
            val receipt = database.operationReceiptDao().get("agy:${chat.id}:$operation") ?: return null
            if (clicked != pending.question && clicked != anchor.currentMessage.id ||
                receipt.objectKey != "conversation:${chat.id}" || receipt.beforeToken != clicked.toString() ||
                receipt.phase !in setOf("DISPATCHING", "UNCONFIRMED") ||
                messageNodeDAO.turn(chat.id.toString(), operation.toString()) != null
            ) return null
        }
        return ReplyPoint(chat.id, chat.generation, chat.replyEpoch, chat.assistantId, question.id, pending.question,
            anchor.id, anchor.currentMessage.id, pending.reply, chat.replyPathStamp)
    }

    internal suspend fun acceptRegeneration(
        point: ReplyPoint, operation: Uuid, clicked: Uuid, request: String,
    ): String = database.withTransaction {
        val id = point.chatId.toString()
        val api = request.isEmpty() || request.startsWith("api:")
        val key = if (api) "reply:$id:$operation" else "agy:$id:$operation"
        val receipts = database.operationReceiptDao()
        val prior = receipts.get(key)
        val targetHash = CliPrompts.hash(request)
        val turn = messageNodeDAO.turn(id, operation.toString())
        if (prior != null) {
            if (prior.beforeToken != clicked.toString() ||
                turn != null && (turn.clickedId != clicked.toString() || turn.anchorNodeId != point.anchor.toString() ||
                    turn.questionNodeId != point.questionNode.toString() || turn.questionId != point.question.toString() ||
                    turn.fromAnswerId != point.from.toString() || turn.generation != point.generation ||
                    turn.replyEpoch != point.epoch || turn.targetStamp.substringBefore(':') != targetHash)
            ) replyConflict()
            return@withTransaction prior.phase
        }
        if (turn != null) replyConflict()
        val chat = readConversation(id) ?: replyConflict()
        if (isDirtyConversation(chat.id) || clicked != point.question && clicked != point.from ||
            point.stamp != chat.replyPathStamp
        ) replyConflict()
        val plan = ReplyPaths.read(database, chat).plan(point, operation)
        if (!plan.regenerate || chat.getMessageNodeByMessageId(point.to) != null) replyConflict()
        messageNodeDAO.insertTurn(ReplyTurnEntity(
            conversationId = id, operationId = operation.toString(), generation = point.generation,
            replyEpoch = point.epoch, pathStamp = point.stamp, targetStamp = "$targetHash:${point.assistantId}:${plan.stamp}",
            clickedId = clicked.toString(), questionNodeId = point.questionNode.toString(),
            questionId = point.question.toString(), anchorNodeId = point.anchor.toString(),
            fromAnswerId = point.from.toString(), replyId = point.to.toString(),
        ))
        if (api) {
            writeReceipt(key, id, "QUEUED", before = clicked.toString(), after = request, domain = "REPLY")
            "QUEUED"
        } else rememberAgyRequest(point.chatId, operation, clicked, "QUEUED", request)
    }

    internal suspend fun finishRegeneration(chatId: Uuid, operation: Uuid, phase: String) = database.withTransaction {
        val receipts = database.operationReceiptDao()
        val key = "reply:$chatId:$operation"
        val receipt = receipts.get(key) ?: return@withTransaction
        if (receipt.phase in setOf("QUEUED", "DISPATCHING") && phase in setOf("FAILED", "CANCELLED")) {
            receipts.advanceReceipt(key, receipt.phase, receipt.afterToken, phase, "", System.currentTimeMillis())
        }
    }

    internal suspend fun interruptedReplyPlan(chat: Conversation): ReplyPlan? = database.withTransaction {
        val id = chat.id.toString()
        val stored = readConversation(id) ?: return@withTransaction null
        if (stored.cliSession != null || isDirtyConversation(chat.id) ||
            stored.generation != chat.generation || stored.replyEpoch != chat.replyEpoch ||
            stored.assistantId != chat.assistantId || stored.replyPathStamp != chat.replyPathStamp
        ) return@withTransaction null
        val pending = stored.messageNodes.asSequence().filter { it.id in stored.replyAnchorIds }
            .flatMap { node -> node.messages.filter { message ->
                message.id != node.currentMessage.id && message.stopped == null && message.getTools().any { it.isPending }
            } }.singleOrNull() ?: return@withTransaction null
        val turn = messageNodeDAO.turnsForReply(id, pending.id.toString()).singleOrNull() ?: return@withTransaction null
        val operation = Uuid.parse(turn.operationId)
        val receipt = database.operationReceiptDao().get("reply:$id:$operation") ?: return@withTransaction null
        if (receipt.domain != "REPLY" || receipt.phase !in setOf("QUEUED", "DISPATCHING") ||
            receipt.objectKey != "conversation:$id" || receipt.beforeToken != turn.clickedId ||
            turn.replyEpoch != stored.replyEpoch || turn.pathStamp != stored.replyPathStamp
        ) return@withTransaction null
        val attempts = receipt.replyAttempts().ifEmpty { listOf(pending.id) }
        val point = turn.point()?.copy(to = attempts.first()) ?: return@withTransaction null
        val anchor = stored.getMessageNodeByMessageId(pending.id) ?: return@withTransaction null
        if (anchor.id != point.anchor || anchor.currentMessage.id != point.from || pending.id != attempts.last() ||
            attempts.any { id -> anchor.messages.none { it.id == id } } ||
            stored.messageNodes.none { it.id == point.questionNode && it.currentMessage.id == point.question }
        ) return@withTransaction null
        val plan = ReplyPaths.read(database, stored).plan(point, operation, attempts = attempts)
        if (plan.stamp != turn.targetStamp.substringAfterLast(':')) return@withTransaction null
        val nodes = plan.target.messageNodes.map { node ->
            val version = when (node.id) {
                point.anchor -> pending.id
                point.questionNode -> turn.replacementQuestionId?.let(Uuid::parse)
                else -> null
            } ?: return@map node
            val index = node.messages.indexOfFirst { it.id == version }
            if (index < 0) return@withTransaction null
            node.copy(selectIndex = index)
        }
        plan.copy(target = plan.target.copy(messageNodes = nodes))
    }

    // API retries get new answer IDs. Only their own checkpoint may extend this ordered list.
    private fun OperationReceiptEntity.replyAttempts(): List<Uuid> =
        if (domain == "REPLY" && phase == "DISPATCHING") JsonInstant.decodeFromString(afterToken) else emptyList()

    internal suspend fun planReplyChange(
        current: Conversation, point: ReplyPoint, operation: Uuid? = null,
    ): ReplyPlan = database.withTransaction {
        val stored = readConversation(current.id.toString()) ?: replyConflict()
        if (isDirtyConversation(current.id) || stored.generation != current.generation ||
            stored.replyEpoch != current.replyEpoch || stored.assistantId != current.assistantId ||
            stored.revision != current.revision && stored.replyStamp(point) != current.replyStamp(point)
        ) replyConflict()
        val owner = if (point.questionNode == null) null else {
            messageNodeDAO.turnsForReply(current.id.toString(), point.to.toString()).singleOrNull()
                ?.takeIf { it.replyEpoch == point.epoch && it.generation == point.generation }
        }
        val plan = ReplyPaths.read(database, stored).plan(point, owner?.operationId?.let(Uuid::parse) ?: operation)
        validateReplyTurn(plan)
        plan
    }

    private suspend fun validateReplyTurn(plan: ReplyPlan): OperationReceiptEntity? {
        val operation = plan.operation ?: return null
        val point = plan.point
        val id = point.chatId.toString()
        val receipts = database.operationReceiptDao()
        val turn = messageNodeDAO.turn(id, operation.toString()) ?: return receipts.get("agy:$id:$operation")
        val receipt = receipts.get("reply:$id:$operation") ?: receipts.get("agy:$id:$operation") ?: replyConflict()
        val recorded = receipt.replyAttempts()
        val latest = if (receipt.phase == "APPLIED") plan.attempts.last() else recorded.lastOrNull() ?: point.to
        if (turn.point() != point.copy(to = latest) || turn.targetStamp.substringAfterLast(':') != plan.stamp ||
            receipt.beforeToken != turn.clickedId || receipt.objectKey != "conversation:$id" ||
            recorded != plan.attempts.take(recorded.size) || receipt.domain != "REPLY" && plan.attempts.size != 1 ||
            receipt.phase !in setOf("QUEUED", "DISPATCHING", "UNCONFIRMED", "APPLIED")
        ) replyConflict()
        return receipt
    }

    internal suspend fun verifyReplyPlanStaged(
        plan: ReplyPlan,
        staged: Conversation,
        expectedAttempts: Map<Uuid, UIMessage>,
    ): Conversation? = database.withTransaction {
        val id = plan.point.chatId.toString()
        val existing = conversationDAO.getConversationByIdIncludingDeleted(id) ?: return@withTransaction null
        if (existing.deletedAt != null ||
            existing.generation != plan.current.generation ||
            existing.replyEpoch != plan.point.epoch ||
            existing.assistantId != plan.current.assistantId.toString() ||
            existing.revision <= staged.revision
        ) return@withTransaction null
        val receipt = runCatching { validateReplyTurn(plan) }.getOrNull() ?: return@withTransaction null
        val expectedAttemptsJson = JsonInstant.encodeToString(plan.attempts)
        if (receipt.phase != "DISPATCHING" ||
            receipt.afterToken != expectedAttemptsJson ||
            (receipt.domain != "REPLY" && plan.attempts.size != 1)
        ) return@withTransaction null
        val durable = readConversation(id) ?: return@withTransaction null
        val anchorNode = durable.messageNodes.firstOrNull { it.id == plan.point.anchor } ?: return@withTransaction null
        if (anchorNode.currentMessage.id != plan.point.from) return@withTransaction null
        if (plan.point.questionNode != null && durable.messageNodes.none { it.id == plan.point.questionNode }) {
            return@withTransaction null
        }
        fun UIMessage.normalizedForStagedDiff(): UIMessage = copy(
            translation = null,
            isSynthetic = false,
            sourceSlots = null,
            referenceSlots = emptySet(),
            partSourceIndexes = null,
        )
        for ((attemptId, expectedMsg) in expectedAttempts) {
            val storedMsg = anchorNode.messages.firstOrNull { it.id == attemptId } ?: return@withTransaction null
            if (storedMsg.normalizedForStagedDiff() != expectedMsg.normalizedForStagedDiff()) {
                return@withTransaction null
            }
        }
        durable
    }

    internal suspend fun commitReplyChange(
        plan: ReplyPlan,
        prepared: Conversation,
        agyOperations: Map<Uuid, Uuid> = emptyMap(),
        confirmedSend: ChatSendStore.Confirmation? = null,
        recovered: AgyPendingTurn? = null,
        invalidatedAttachedIds: Set<Uuid> = emptySet(),
    ): Conversation = withContext(NonCancellable) {
        persistConversation(
            prepared, history = HistoryWrite.Reply(plan), agyOperations = agyOperations,
            confirmedSend = confirmedSend, recovered = recovered, invalidatedAttachedIds = invalidatedAttachedIds,
        )
    }

    internal suspend fun archiveRecoveredReply(
        current: Conversation, pending: AgyPendingTurn, reply: UIMessage,
    ): Conversation = withContext(NonCancellable) {
        persistConversation(current, recovered = pending, agyOperations = pending.operations, history = HistoryWrite.Archive(reply))
    }

    internal data class DeletionImpact(val count: Int, val stamp: String)

    internal suspend fun messageDeletionImpact(chatId: Uuid, messageId: Uuid): DeletionImpact? =
        database.withTransaction {
            val id = chatId.toString()
            if (messageNodeDAO.choices(id).none { it.answerId == messageId.toString() }) return@withTransaction null
            val chat = readConversation(id) ?: return@withTransaction null
            if (isDirtyConversation(chatId)) replyConflict()
            ReplyPaths.read(database, chat).deletionImpact(messageId)
        }

    internal suspend fun commitMessageChange(
        prepared: Conversation,
        deletion: Deletion? = null,
        undo: Deletion? = null,
        invalidatedAttachedIds: Set<Uuid> = emptySet(),
        freezeUnwrittenSends: Boolean = false,
        operationId: String = "",
        retainedFiles: List<AttachmentRetentionEntity> = emptyList(),
        deletedMessageIds: Set<Uuid> = emptySet(),
        cancelConflictingAttached: Boolean = false,
        expectedDeletionImpact: String? = null,
        editedFrom: Uuid? = null,
    ): Conversation = withContext(NonCancellable) {
        persistConversation(
            prepared, history = HistoryWrite.Edit(deletion, undo, expectedDeletionImpact, editedFrom),
            invalidatedAttachedIds = invalidatedAttachedIds, freezeUnwrittenSends = freezeUnwrittenSends,
            operationId = operationId, retainedFiles = retainedFiles, deletedMessageIds = deletedMessageIds,
            cancelConflictingAttached = cancelConflictingAttached,
        )
    }

    /**
     * Import of a conversation whose id may have been used before (backup importers derive stable
     * ids). A deleted conversation with that id is replaced by the imported copy; a live one is not.
     */
    suspend fun importConversation(conversation: Conversation) {
        if (CreatorAssistantDefinition.isCreator(conversation.assistantId)) return
        val id = conversation.id.toString()
        val importedNodes = conversation.messageNodes.map { node ->
            node.copy(messages = node.messages.map { it.detachedForImport() })
        }
        val (_, mySeq) = beginBaselineWrite(id)
        var candidateLogs: Set<String> = emptySet()
        var candidateCodemodeLogs: Set<String> = emptySet()
        var replaced = false
        var replacement: ConversationEntity? = null
        try {
            val imported = database.withTransaction {
                val existing = conversationDAO.getConversationByIdIncludingDeleted(id)
                if (existing != null && existing.deletedAt == null) return@withTransaction false
                val generation = if (existing != null) {
                    replaced = true
                    candidateLogs = collectSubagentLogNames(listOf(id))
                    candidateCodemodeLogs = collectCodemodeLogNames(listOf(id))
                    workLedger.forgetConversation(id)
                    val receipts = database.operationReceiptDao()
                    val stale = receipts.listByObject("conversation:$id").filter {
                        it.domain in setOf("CHAT_FORK", "MESSAGE_DELETE", "MESSAGE_DELETE_REFERENCES", "REPLY", "CHAT_SEND") ||
                            it.operationId.startsWith("agy:$id:") || it.operationId.startsWith("web-send:$id:")
                    }.map { it.operationId }
                    (stale + listOf("workspace-binding:$id", "agy-restore:$id", "agy-search:$id"))
                        .chunked(SQL_IN_CHUNK).forEach { receipts.deleteByIds(it) }
                    receipts.deleteByDomainAndObject(
                        me.rerere.rikkihub.service.BACKGROUND_SHELL_RECEIPT_DOMAIN,
                        id,
                    )
                    database.codexDialogDao().remove(id)
                    conversationDAO.delete(existing)
                    messageFtsManager.deleteConversationSync(id)
                    favoriteDAO.deleteOrphanNodeFavorites()
                    // An import can reuse the original id, creation time and title while a title request is in flight.
                    existing.generation + 1
                } else conversation.generation
                val cli = conversation.cliSession?.detachedForImport()?.let { session ->
                    val settings = settingsFlow?.value ?: return@let session
                    val assistant = settings.getAssistantById(conversation.assistantId) ?: return@let session
                    session.forWorkspacePermission(settings, assistant)
                }
                insertConversation(conversation.copy(
                    messageNodes = importedNodes,
                    generation = generation,
                    revision = 0,
                    replyEpoch = 0,
                    replyAnchorIds = emptySet(),
                    cliSession = cli,
                ))
                if (replaced) replacement = conversationDAO.getConversationByIdIncludingDeleted(id)
                true
            }
            if (!imported) return
            if (replaced) {
                clearFreehand(id)
                me.rerere.rikkihub.service.ContextJournal.purgeReplacement(id)
                runCatching { purgeBackgroundTasksForConversation?.invoke(id) }
                forgetLocalChatData(id)
            }
        } finally {
            finishBaselineWrite(id, mySeq, committed = false, nextBaseline = null)
        }
        dirtyConversationIds.remove(id)
        dirtyNodeSignatures.remove(id)
        if (!database.inTransaction()) {
            replacement?.let { clearAgyData(id, it) }
            if (candidateLogs.isNotEmpty()) cleanupOrphanSubagentLogs(candidateLogs)
            if (candidateCodemodeLogs.isNotEmpty()) cleanupOrphanCodemodeLogs(candidateCodemodeLogs)
        }
    }

    /** Ordinary row projection incl. tombstones (no message bodies). */
    suspend fun managedRow(conversationId: Uuid): Conversation? =
        conversationDAO.getConversationByIdIncludingDeleted(conversationId.toString())
            ?.let { conversationEntityToConversation(it, emptyList()) }

    /** Full tree including a tombstoned row (management read projection only). */
    suspend fun managedTree(conversationId: Uuid): Conversation? =
        readConversation(conversationId.toString(), includeDeleted = true)

    /** Conversation page for the creator's read tools (all assistants except [excludedAssistantId]). */
    suspend fun managedConversationPage(excludedAssistantId: Uuid, filter: String, offset: Int, limit: Int) =
        conversationDAO.managedConversationPage(excludedAssistantId.toString(), filter, limit, offset)

    /** Reference projection for "no other reference" predicate baselines. */
    suspend fun referenceRows(): List<me.rerere.rikkihub.data.db.dao.ConversationReferenceRow> =
        conversationDAO.referenceRows()

    /** Non-blocking management receipt (outside a business transaction). */
    suspend fun writeManagementReceipt(operationId: String, objectKey: String, after: String) {
        val now = System.currentTimeMillis()
        database.operationReceiptDao().upsert(
            OperationReceiptEntity(operationId = operationId, domain = "MANAGEMENT", objectKey = objectKey,
                phase = "APPLIED", afterToken = after, createdAt = now, updatedAt = now)
        )
    }

    internal suspend fun rememberAgyRequest(
        id: Uuid, operation: Uuid, message: Uuid, phase: String, selection: String = "",
    ): String = database.withTransaction {
        val key = "agy:$id:$operation"
        val prior = database.operationReceiptDao().get(key)
        if (prior != null) {
            if (prior.beforeToken != message.toString()) throw MutationConflictException("Regeneration target changed")
            if (phase == "QUEUED" && prior.phase == "QUEUED" && prior.afterToken != selection) {
                throw MutationConflictException("WORKSPACE_CHANGED")
            }
            if (phase == "QUEUED" || prior.phase == "APPLIED") return@withTransaction prior.phase
        }
        val owner = if (phase == "JOINED") database.operationReceiptDao().get(selection) else null
        val terminal = owner?.takeIf { it.phase in setOf("APPLIED", "FAILED", "CANCELLED") }
        val actual = terminal?.phase ?: phase
        writeReceipt(key, id.toString(), actual, before = message.toString(), after = terminal?.afterToken ?: selection)
        if (actual == "APPLIED" || actual == "FAILED" || actual == "CANCELLED") {
            database.operationReceiptDao().finishJoinedRequests("conversation:$id", key, actual, selection, System.currentTimeMillis())
        }
        actual
    }

    /** Durable operation receipt (written in the same Room transaction as the business row). */
    suspend fun operationReceipt(operationId: String): OperationReceiptEntity? {
        val dao = database.operationReceiptDao()
        val receipt = dao.get(operationId) ?: return null
        if (receipt.phase != "JOINED") return receipt
        val owner = dao.get(receipt.afterToken) ?: return receipt.copy(phase = "DISPATCHING")
        return receipt.copy(phase = owner.phase, afterToken = owner.afterToken)
    }

    internal suspend fun removeManagementReceipts(operationIds: Set<String>) {
        val keys = operationIds.flatMap { listOf(it, "mgmt:$it") }
        keys.chunked(SQL_IN_CHUNK).forEach { database.operationReceiptDao().deleteManagementReceipts(it) }
    }

    /** Retention rows for managed upload files a command stopped referencing (never immediate deletion). */
    fun retentionForReleasedFiles(conversationId: Uuid, urls: Collection<String>, reason: String): List<AttachmentRetentionEntity> {
        val byPath = urls.mapNotNull { url ->
            extractUploadRelativePath(url)?.let { it to url }
        }.toMap()
        return retentionEntries(conversationId.toString(), byPath.keys, byPath, reason, RETENTION_TTL_MILLIS)
    }

    suspend fun isSoftDeleted(conversationId: Uuid): Boolean =
        conversationDAO.getConversationByIdIncludingDeleted(conversationId.toString())?.deletedAt != null

    /**
     * 命令层持久化：CAS 整树写 + 附件保留租约 + operation receipt 同一 Room 事务。
     * conversation.revision/generation 即 CAS 期望值（由调用方从最新行/内存态取）。
     */
    suspend fun persistConversationCas(
        conversation: Conversation,
        operationId: String = "",
        operationBeforeToken: String = "",
        retainedFiles: List<AttachmentRetentionEntity> = emptyList(),
        freezeUnwrittenSends: Boolean = false,
        cancelConflictingAttached: Boolean = false,
        expectedExisting: Boolean? = null,
        onTransactionCommit: (suspend () -> Unit)? = null,
    ) = persistConversation(
        conversation,
        operationId,
        operationBeforeToken = operationBeforeToken,
        retainedFiles = retainedFiles,
        freezeUnwrittenSends = freezeUnwrittenSends,
        cancelConflictingAttached = cancelConflictingAttached,
        expectedExisting = expectedExisting,
        onTransactionCommit = onTransactionCommit,
    ).revision

    private sealed interface HistoryWrite {
        data class Reply(val plan: ReplyPlan, val checkpoint: Boolean = false) : HistoryWrite
        data class Edit(
            val deletion: Deletion?, val undo: Deletion?,
            val expectedDeletionImpact: String? = null, val editedFrom: Uuid? = null,
        ) : HistoryWrite
        data class Archive(val reply: UIMessage) : HistoryWrite
    }

    /**
     * 单事务更新会话、路径、节点和搜索索引。
     *
     * - 已存在的活跃行：`updateCas(revision, generation)` ——并发写回退/越权写
     *   会命中 0 行并抛 [MutationConflictException]，不再静默覆盖。
     * - 新行：`insert`（行已存在但被软删除时按冲突抛错，禁止旧快照复活墓碑）。
     * - dirty 会话（跳页加载）：**增量节点 upsert**——只写签名变化的节点，
     *   不删不重排（修改/新增能落库；已损坏节点页仍被保护不丢失）。
     * - [operationId] 非空时在同一事务写 operation receipt（INTENT 相位由
     *   调用方在提交前写；这里只记 APPLIED 相位，失败由调用方记 FAILED）。
     */
    private suspend fun persistConversation(
        prepared: Conversation,
        operationId: String = "",
        operationBeforeToken: String = "",
        retainedFiles: List<AttachmentRetentionEntity> = emptyList(),
        deletedMessageIds: Set<Uuid> = emptySet(),
        agyOperations: Map<Uuid, Uuid> = emptyMap(),
        recovered: AgyPendingTurn? = null,
        queued: ChatSendStore.Target? = null,
        confirmedSend: ChatSendStore.Confirmation? = null,
        freezeUnwrittenSends: Boolean = false,
        invalidatedAttachedIds: Set<Uuid> = emptySet(),
        cancelConflictingAttached: Boolean = false,
        requireAttachedCancel: Pair<Uuid, Uuid>? = null,
        expectedExisting: Boolean? = null,
        history: HistoryWrite? = null,
        onTransactionCommit: (suspend () -> Unit)? = null,
        writeRelated: (suspend () -> Unit)? = null,
    ): Conversation {
        val conversationId = prepared.id.toString()
        val replyPlan = (history as? HistoryWrite.Reply)?.plan
        val edit = history as? HistoryWrite.Edit
        val deletion = edit?.deletion
        val undo = edit?.undo
        val checkpoint = history is HistoryWrite.Reply && history.checkpoint
        val changingPath = history is HistoryWrite.Edit || history is HistoryWrite.Reply && !checkpoint
        val deferSearch = prepared.cliSession?.agentId == CliAgent.AGY
        val (cached, mySeq) = beginBaselineWrite(conversationId)
        var saved = prepared
        var policies = emptyList<String>()
        var committed = false
        var nextBaseline: PersistedConversationBaseline? = null
        var dirtyChanges: Pair<Map<String, String>, Map<String, String>>? = null
        var deferredPlan: FtsWritePlan? = null
        suspend fun index(plan: FtsWritePlan): Pair<Map<String, Map<String, PersistedFtsEntry>>?, Long> {
            if (!deferSearch) return executeFtsWritePlan(plan, deferred = false)
            deferredPlan = plan
            return null to database.ftsRebuildRuntime.baselineEpoch()
        }
        val detachedCodemodeLogs = LinkedHashSet<String>()
        try {
            database.withTransaction {
                if (operationId.startsWith("web-send:$conversationId:")) {
                    val key = "chat-send:" + operationId.removePrefix("web-send:")
                    if (database.operationReceiptDao().get(key)?.phase == "CANCELLED") {
                        throw MutationConflictException("SEND_CANCELLED")
                    }
                }
                val existing = conversationDAO.getConversationByIdIncludingDeleted(conversationId)
                when (expectedExisting) {
                    true -> if (existing == null || existing.deletedAt != null || existing.generation != prepared.generation) {
                        throw MutationConflictException(
                            "Expected existing live conversation $conversationId for generation ${prepared.generation}"
                        )
                    }
                    false -> if (existing != null) {
                        throw MutationConflictException("Conversation $conversationId already exists")
                    }
                    null -> Unit
                }
                val durableGeneration: Long
                val newRevision: Long
                var conversation = prepared
                var dirty = conversationId in dirtyConversationIds
                var previous = cached?.takeIf {
                    existing != null && it.generation == existing.generation && it.revision == existing.revision &&
                        it.replyEpoch == existing.replyEpoch
                }
                var parked = emptySet<String>()
                var receipt: OperationReceiptEntity? = null
                if (existing == null) {
                    if (history != null || prepared.replyEpoch != 0L) replyConflict()
                    newRevision = 1
                    durableGeneration = conversation.generation
                    conversationDAO.insert(
                        conversationToConversationEntity(conversation).copy(revision = newRevision, generation = durableGeneration)
                    )
                } else {
                    if (existing.deletedAt != null) {
                        throw MutationConflictException(
                            "conversation $conversationId is soft-deleted; restore it before writing"
                        )
                    }
                    if (writeRelated != null || existing.generation != prepared.generation) replyConflict()
                    if (replyPlan != null) receipt = validateReplyTurn(replyPlan)
                    if (receipt?.phase == "APPLIED" || undo != null &&
                        database.operationReceiptDao().get("message-delete:$conversationId:${undo.token}")?.phase == "ROLLED_BACK"
                    ) {
                        saved = readConversation(conversationId) ?: replyConflict()
                        return@withTransaction
                    }
                    if (existing.replyEpoch != prepared.replyEpoch) {
                        if (replyPlan != null && !replyPlan.regenerate && existing.replyEpoch == replyPlan.point.epoch + 1) {
                            val point = replyPlan.point
                            val current = readConversation(conversationId) ?: replyConflict()
                            if (current.messageNodes.any { it.id == point.anchor && it.currentMessage.id == point.to }) {
                                saved = current
                                return@withTransaction
                            }
                        }
                        replyConflict()
                    }
                    val reconcile = history != null || recovered != null || existing.hasReplyTails && !dirty &&
                        previous?.let { sameVersionLayout(it, prepared) } != true
                    if (reconcile || previous == null && !dirty) {
                        val raw = linkedMapOf<String, PersistedNodeSig>()
                        val loaded = conversationEntityToConversation(existing, loadMessageNodes(conversationId, raw))
                        dirty = isDirtyConversation(loaded.id)
                        if (dirty && (history != null || recovered != null)) replyConflict()
                        if (!dirty && reconcile) {
                            if (raw.size != loaded.messageNodes.size || loaded.messageNodes.any { node ->
                                    raw.getValue(node.id.toString()).selectIndex !in node.messages.indices
                                }) replyConflict()
                            val paths = ReplyPaths.read(database, loaded)
                            val before = paths.original
                            if (recovered != null && history !is HistoryWrite.Archive) {
                                val turns = messageNodeDAO.turnsForReply(conversationId, recovered.reply.toString())
                                if (turns.isNotEmpty()) {
                                    val turn = turns.singleOrNull() ?: replyConflict()
                                    if (turn.generation != existing.generation || turn.replyEpoch != existing.replyEpoch ||
                                        turn.attemptId != recovered.attemptId || turn.questionId != recovered.question.toString() ||
                                        turn.operationId != replyPlan?.operation?.toString()
                                    ) replyConflict()
                                } else if (replyPlan != null) {
                                    val encoded = before.cliSession?.agyPendingTurn ?: replyConflict()
                                    if (JsonInstant.decodeFromString<AgyPendingTurn>(encoded) != recovered ||
                                        replyPlan.operation != recovered.operations.keys.firstOrNull() ||
                                        legacyReplyPoint(before, recovered) != replyPlan.point
                                    ) replyConflict()
                                } else {
                                    val existingAnswer = before.getMessageNodeByMessageId(recovered.reply)
                                    if (existingAnswer != null && existingAnswer.currentMessage.id != recovered.reply) replyConflict()
                                }
                            }
                            if (replyPlan != null && !replyPlan.regenerate && before.messageNodes.any {
                                    it.id == replyPlan.point.anchor && it.currentMessage.id == replyPlan.point.to
                                }
                            ) {
                                saved = before
                                return@withTransaction
                            }
                            conversation = when (history) {
                                is HistoryWrite.Archive -> {
                                    val (archived, owner) = archiveReply(paths, before, prepared, checkNotNull(recovered), history.reply)
                                    receipt = owner
                                    archived
                                }
                                is HistoryWrite.Reply -> {
                                    val rebased = rebaseReply(history.plan, before, prepared)
                                    paths.applyPlan(history.plan, rebased, checkpoint)
                                }
                                is HistoryWrite.Edit, null -> paths.edit(
                                    prepared, deletion, undo, deletedMessageIds, edit != null,
                                    edit?.expectedDeletionImpact, edit?.editedFrom,
                                )
                            }
                            if (changingPath) conversation = conversation.copy(replyEpoch = existing.replyEpoch + 1)
                            paths.save { encodeNode(it).second }
                            parked = paths.parkedIds
                            policies = paths.policies
                            for ((position, selection, node) in paths.loaded) {
                                raw[node.id.toString()] = PersistedNodeSig(position, selection, node.messages)
                            }
                            if (conversation.messageNodes.any { it.id.toString() in parked }) replyConflict()
                            if (deletion != null) {
                                val urls = before.localFileUrls() - conversation.localFileUrls()
                                writeRetentionSync(retentionForReleasedFiles(before.id, urls, "message-delete"))
                            }
                        }
                        if (!dirty) previous = PersistedConversationBaseline(
                            generation = existing.generation,
                            revision = existing.revision,
                            replyEpoch = existing.replyEpoch,
                            ftsEpoch = previous?.ftsEpoch ?: database.ftsRebuildRuntime.baselineEpoch(),
                            nodes = raw,
                            ftsByNode = previous?.ftsByNode,
                        )
                    }
                    val entity = conversationToConversationEntity(conversation)
                    val updated = conversationDAO.updateCas(
                        id = conversationId,
                        expectedRevision = conversation.revision,
                        expectedGeneration = conversation.generation,
                        assistantId = entity.assistantId,
                        title = entity.title,
                        nodes = entity.nodes,
                        createAt = entity.createAt,
                        updateAt = entity.updateAt,
                        chatSuggestions = entity.chatSuggestions,
                        isPinned = entity.isPinned,
                        customSystemPrompt = entity.customSystemPrompt,
                        modeInjectionIds = entity.modeInjectionIds,
                        lorebookIds = entity.lorebookIds,
                        diceIds = entity.diceIds,
                        workspaceCwd = entity.workspaceCwd,
                        workspaceCwdScoped = entity.workspaceCwdScoped,
                        folderId = entity.folderId,
                        tavernMetadata = entity.tavernMetadata,
                        characterId = entity.characterId,
                        cliSession = entity.cliSession,
                        compression = entity.compression,
                        collaborationOverride = entity.collaborationOverride,
                        expectedReplyEpoch = prepared.replyEpoch,
                        replyEpoch = conversation.replyEpoch,
                        workspaceSelection = entity.workspaceSelection,
                    )
                    if (updated == 0) {
                        throw MutationConflictException(
                            "conversation $conversationId CAS failed: expected revision=" +
                                "${conversation.revision}/generation=${conversation.generation}"
                        )
                    }
                    newRevision = conversation.revision + 1
                    durableGeneration = existing.generation
                }
                if (existing?.assistantId != conversation.assistantId.toString()) {
                    adoptWorkspaceBinding(conversationId, conversation.assistantId, durableGeneration, conversation)
                }
                if (dirty) {
                    // 增量写回——签名基线内未变节点跳过；不删除库内已有节点。
                    val signatures = dirtyNodeSignatures.getOrPut(conversationId) { emptyMap() }
                    val changed = mutableMapOf<String, String>()
                    val batch = NodeBatch(messageNodeDAO::upsertChangedNodes)
                    conversation.messageNodes.forEachIndexed { index, node ->
                        val id = node.id.toString()
                        val signature = nodeSignature(node)
                        if (signatures[id] == signature) return@forEachIndexed
                        val stored = messageNodeDAO.getNodeById(conversationId, id)
                        if (existing?.hasReplyTails == true && stored != null) {
                            val versions = decodeStoredMessages(stored.messages)
                            if (stored.selectIndex != node.selectIndex || versions.map { it.id } != node.messages.map { it.id }) {
                                replyConflict()
                            }
                        }
                        if (stored != null && id !in signatures) replyConflict()
                        val position = stored?.nodeIndex ?: index
                        val (_, json) = encodeNode(node)
                        batch.add(MessageNodeEntity(id, conversationId, position, json, node.selectIndex))
                        changed[id] = signature
                    }
                    if (changed.isNotEmpty()) {
                        batch.flush()
                        dirtyChanges = signatures to changed
                        index(
                            FtsWritePlan.Delta(
                                conversationId = conversationId,
                                changedNodes = conversation.messageNodes.filter { it.id.toString() in changed },
                                removedNodeIds = emptyList(),
                                cachedFtsByNode = null,
                                cachedFtsEpoch = 0L,
                                validNodeIds = null,
                                dirty = true,
                            )
                        )
                    } else {
                        Log.d(TAG, "dirty conversation $conversationId: no node changes to persist")
                    }
                } else if (existing == null) {
                    val nodes = saveMessageNodes(conversationId, conversation.messageNodes)
                    val txFtsEpoch = database.ftsRebuildRuntime.baselineEpoch()
                    val (nextFts, usedEpoch) = index(
                        FtsWritePlan.NewConversation(conversation, expectedFtsEpoch = txFtsEpoch)
                    )
                    nextBaseline = PersistedConversationBaseline(
                        generation = durableGeneration,
                        revision = newRevision,
                        replyEpoch = conversation.replyEpoch,
                        ftsEpoch = usedEpoch,
                        nodes = nodes,
                        ftsByNode = nextFts,
                    )
                } else {
                    val prevBaseline = checkNotNull(previous)
                    val delta = writeActiveNodes(conversation, prevBaseline, parked, detachedCodemodeLogs)
                    val plan = if (undo != null || deletion != null || history is HistoryWrite.Archive) {
                        FtsWritePlan.FullReconcile(conversation)
                    } else {
                        FtsWritePlan.Delta(
                            conversationId = conversationId,
                            changedNodes = delta.changed,
                            removedNodeIds = delta.removed,
                            cachedFtsByNode = prevBaseline.ftsByNode,
                            cachedFtsEpoch = prevBaseline.ftsEpoch,
                            validNodeIds = if (existing.hasReplyTails || parked.isNotEmpty()) null else delta.nodes.keys,
                            dirty = false,
                        )
                    }
                    val (nextFts, usedEpoch) = index(plan)
                    nextBaseline = PersistedConversationBaseline(
                        generation = durableGeneration,
                        revision = newRevision,
                        replyEpoch = conversation.replyEpoch,
                        ftsEpoch = usedEpoch,
                        nodes = delta.nodes,
                        ftsByNode = nextFts,
                    )
                }
                val affected = deletedMessageIds + deletion?.affected.orEmpty()
                if (!dirty && existing != null && affected.isNotEmpty()) {
                    val deleted = affected.toMutableSet()
                    for (node in conversation.messageNodes) for (message in node.messages) deleted.remove(message.id)
                    if (existing.hasReplyTails) {
                        for (message in deleted.toList()) if (hasOriginalMessage(conversation.id, message)) deleted.remove(message)
                        if (deletion != null) {
                            for (tail in messageNodeDAO.tails(conversationId)) {
                                if (tail.undoToken != deletion.token.toString()) continue
                                var offset = 0
                                while (offset < (tail.parkedCount ?: 0)) {
                                    val page = messageNodeDAO.getTailNodesPaged(conversationId, tail.tailId, 16, offset)
                                    if (page.isEmpty()) replyConflict()
                                    for (row in page) decodeStoredMessages(row.messages).mapTo(deleted) { it.id }
                                    offset += page.size
                                }
                            }
                        }
                    }
                    forgetDeletedMessages(conversationId, deleted, retain = deletion != null)
                }
                if (deferredPlan != null) {
                    val priorPending = database.operationReceiptDao().get("agy-search:$conversationId")
                    if (!dirty && priorPending != null && priorPending.domain == "AGY_SEARCH" && priorPending.phase == "PENDING") {
                        deferredPlan = FtsWritePlan.FullReconcile(conversation)
                    }
                    markPendingIndex(conversationId, durableGeneration, newRevision)
                }
                writeRetentionSync(retainedFiles)
                if (changingPath && existing?.hasInputs == true) {
                    chatSends.holdChangedInTransaction(conversation)
                }
                if (freezeUnwrittenSends && history == null) {
                    database.operationReceiptDao().suspendInputs(
                        "conversation:$conversationId", "HELD", System.currentTimeMillis(),
                    )
                }
                if (requireAttachedCancel != null) {
                    val (msgId, runId) = requireAttachedCancel
                    if (!chatSends.cancelAttachedStrictInTransaction(conversation.id, msgId, runId)) {
                        throw MutationConflictException("Attached send changed or is no longer held")
                    }
                }
                if (cancelConflictingAttached) {
                    chatSends.cancelAttachedInTransaction(conversation.id, messageIds = null)
                } else if (invalidatedAttachedIds.isNotEmpty()) {
                    chatSends.cancelAttachedInTransaction(conversation.id, invalidatedAttachedIds)
                }
                if (queued != null) {
                    chatSends.advance(conversation.id, queued, listOf("PREPARING"), if (queued.answer) "ATTACHED" else "APPLIED")
                }
                if (confirmedSend != null) {
                    chatSends.confirmInTransaction(
                        conversation.id, confirmedSend.target, confirmedSend.afterToken, confirmedSend.replyId,
                    )
                }
                if (recovered != null && recovered.attemptId != null && recovered.candidate.acpSessionId != null) {
                    chatSends.confirmRecoveredInTransaction(
                        conversation.id, recovered.question, recovered.attemptId,
                        recovered.candidate.acpSessionId, recovered.reply,
                    )
                }
                if (recovered?.workId != null && recovered.workAttempt != null) {
                    workLedger.recoverAgyReply(recovered.workId, recovered.workAttempt,
                        checkNotNull(recovered.candidate.acpSessionId), conversationId, recovered.attemptId)
                }
                if (recovered != null && agyOperations.isEmpty()) {
                    database.operationReceiptDao().finishJoinedRequests("conversation:$conversationId",
                        "agy:$conversationId:${recovered.reply}", "APPLIED", "$durableGeneration:$newRevision", System.currentTimeMillis())
                }
                if (checkpoint && receipt?.domain == "REPLY") {
                    val attempts = JsonInstant.encodeToString(checkNotNull(replyPlan).attempts)
                    if (receipt.afterToken != attempts && database.operationReceiptDao().advanceReceipt(
                            receipt.operationId, receipt.phase, receipt.afterToken, "DISPATCHING", attempts, System.currentTimeMillis(),
                        ) != 1
                    ) replyConflict()
                } else if (receipt != null && !checkpoint) {
                    val version = "$durableGeneration:$newRevision"
                    val receipts = database.operationReceiptDao()
                    val now = System.currentTimeMillis()
                    if (receipts.advanceReceipt(receipt.operationId, receipt.phase, receipt.afterToken, "APPLIED", version, now) != 1) {
                        replyConflict()
                    }
                    receipts.finishJoinedRequests("conversation:$conversationId", receipt.operationId, "APPLIED", version, now)
                }
                agyOperations.forEach { (operation, message) ->
                    val owner = "agy:$conversationId:$operation"
                    if (replyPlan?.operation == operation || owner == receipt?.operationId) return@forEach
                    val version = "$durableGeneration:$newRevision"
                    writeReceipt(owner, conversationId, "APPLIED", before = message.toString(), after = version)
                    database.operationReceiptDao().finishJoinedRequests("conversation:$conversationId", owner,
                        "APPLIED", version, System.currentTimeMillis())
                }
                if (operationId.isNotBlank()) {
                    writeReceipt(
                        operationId = operationId,
                        conversationId = conversationId,
                        phase = "APPLIED",
                        before = operationBeforeToken,
                        after = "${conversation.generation}:$newRevision",
                    )
                }
                writeRelated?.invoke()
                onTransactionCommit?.invoke()
                saved = conversation.copy(revision = newRevision)
            }
            committed = true
            dirtyChanges?.let { (before, changed) ->
                val updated = if (database.inTransaction()) before - changed.keys else before + changed
                dirtyNodeSignatures.replace(conversationId, before, updated)
            }
            deferredPlan?.let { plan ->
                val indexed = finishPendingIndex(
                    id = conversationId,
                    expectedGeneration = saved.generation,
                    expectedRevision = saved.revision,
                    expectedReplyEpoch = saved.replyEpoch,
                    plan = plan,
                )
                if (indexed != null) {
                    nextBaseline = nextBaseline?.copy(ftsByNode = indexed.first, ftsEpoch = indexed.second)
                }
            }
        } finally {
            finishBaselineWrite(conversationId, mySeq, committed, nextBaseline)
        }
        if (committed && deletion == null && !database.inTransaction() && detachedCodemodeLogs.isNotEmpty()) {
            cleanupOrphanCodemodeLogs(detachedCodemodeLogs)
        }
        if (!database.inTransaction()) for (policy in policies) ContextJournal.restoreReplyPolicy(saved, policy)
        return saved
    }

    private suspend fun archiveReply(
        paths: ReplyPaths,
        before: Conversation,
        prepared: Conversation,
        pending: AgyPendingTurn,
        lateReply: UIMessage,
    ): Pair<Conversation, OperationReceiptEntity> {
        val conversationId = before.id.toString()
        if (before.revision != prepared.revision || before.assistantId != prepared.assistantId ||
            pending.reply != lateReply.id || pending.stoppedByUser
        ) replyConflict()
        val turn = messageNodeDAO.turnsForReply(conversationId, pending.reply.toString()).singleOrNull()
            ?: replyConflict()
        val point = turn.point() ?: replyConflict()
        val owner = database.operationReceiptDao().get("agy:$conversationId:${turn.operationId}") ?: replyConflict()
        if (turn.attemptId == null || turn.attemptId != pending.attemptId ||
            owner.phase !in setOf("DISPATCHING", "UNCONFIRMED") ||
            point.question != pending.question
        ) replyConflict()
        val cli = before.cliSession ?: replyConflict()
        val encoded = cli.pendingTurns().singleOrNull {
            val attempt = JsonInstant.decodeFromString<AgyPendingTurn>(it)
            attempt.reply == pending.reply && attempt.attemptId == pending.attemptId && !attempt.stoppedByUser
        } ?: replyConflict()
        val archived = paths.archive(point, pending, lateReply).copy(cliSession = cli.copy(
            agyPendingTurn = cli.agyPendingTurn?.takeUnless { it == encoded },
            agyUnsettled = cli.agyUnsettled - encoded,
        ))
        return archived to owner
    }

    private data class NodeDelta(
        val nodes: Map<String, PersistedNodeSig>,
        val changed: List<MessageNode>,
        val removed: List<String>,
    )

    private suspend fun writeActiveNodes(
        conversation: Conversation,
        prevBaseline: PersistedConversationBaseline,
        parked: Set<String>,
        detachedCodemodeLogs: MutableSet<String>,
    ): NodeDelta {
        val conversationId = conversation.id.toString()
        val nextNodes = LinkedHashMap<String, PersistedNodeSig>(conversation.messageNodes.size * 2)
        val batch = NodeBatch(messageNodeDAO::insertAll)
        val contentUpsertNodes = mutableListOf<MessageNode>()
        val metaOnlyUpdates = mutableListOf<Triple<String, Int, Int>>()

        conversation.messageNodes.forEachIndexed { index, node ->
            val nodeId = node.id.toString()
            val prev = prevBaseline.nodes[nodeId]
            // 另一个读者仍可能持有等值副本。弱引用失效不能让未改动的旧大节点重新走写入预算。
            val previousMessages = prev?.let { signature ->
                signature.messages.get() ?: messageNodeDAO.getNodeById(conversationId, nodeId)
                    ?.let { decodeStoredMessages(it.messages) }
            }
            if (prev != null && (previousMessages === node.messages || previousMessages == node.messages)) {
                val moved = prev.nodeIndex != index || prev.selectIndex != node.selectIndex
                if (moved) metaOnlyUpdates.add(Triple(nodeId, index, node.selectIndex))
                nextNodes[nodeId] = if (!moved && previousMessages === node.messages) {
                    prev
                } else {
                    prev.copy(
                        nodeIndex = index,
                        selectIndex = node.selectIndex,
                        messages = WeakReference(node.messages),
                    )
                }
            } else {
                val (stored, json) = encodeNode(node)
                val next = PersistedNodeSig(index, node.selectIndex, node.messages, stored)
                if (prev != null && prev.codemodeLogs.isNotEmpty()) {
                    detachedCodemodeLogs.addAll(prev.codemodeLogs - next.codemodeLogs)
                }
                nextNodes[nodeId] = next
                batch.add(MessageNodeEntity(nodeId, conversationId, index, json, node.selectIndex))
                contentUpsertNodes.add(node)
            }
        }
        batch.flush()

        val removedNodeIds = prevBaseline.nodes.keys.filter { it !in nextNodes && it !in parked }
        if (removedNodeIds.isNotEmpty()) {
            for (removedId in removedNodeIds) {
                detachedCodemodeLogs.addAll(prevBaseline.nodes.getValue(removedId).codemodeLogs)
            }
            removedNodeIds.chunked(SQL_IN_CHUNK).forEach { chunk ->
                messageNodeDAO.deleteByIds(conversationId, chunk)
            }
            removedNodeIds
                .map { NodeFavoriteAdapter.buildRefKey(conversationId, it) }
                .chunked(SQL_IN_CHUNK)
                .forEach { chunk -> favoriteDAO.deleteByRefKeys(chunk) }
        }

        for ((nodeId, nodeIndex, selectIndex) in metaOnlyUpdates) {
            messageNodeDAO.updatePositionAndSelection(conversationId, nodeId, nodeIndex, selectIndex)
        }

        return NodeDelta(nextNodes, contentUpsertNodes, removedNodeIds)
    }

    private fun sameVersionLayout(baseline: PersistedConversationBaseline, chat: Conversation): Boolean {
        val nodes = chat.messageNodes
        if (nodes.size < baseline.nodes.size) return false
        for ((index, entry) in baseline.nodes.entries.withIndex()) {
            val node = nodes[index]
            if (entry.key != node.id.toString() || entry.value.selectIndex != node.selectIndex) return false
            val old = entry.value.messages.get() ?: return false
            if (old !== node.messages && (old.size != node.messages.size ||
                    old.indices.any { old[it].id != node.messages[it].id })) return false
        }
        return true
    }

    private fun rebaseReply(plan: ReplyPlan, current: Conversation, prepared: Conversation): Conversation {
        val prior = plan.current
        if (prior.id != prepared.id || prior.generation != prepared.generation || prior.assistantId != prepared.assistantId ||
            prior.workspaceCwd != current.workspaceCwd || prior.workspaceCwdScoped != current.workspaceCwdScoped ||
            prior.workspaceSelection != current.workspaceSelection ||
            prior.customSystemPrompt != current.customSystemPrompt || prior.tavernMetadata != current.tavernMetadata ||
            prior.modeInjectionIds != current.modeInjectionIds || prior.lorebookIds != current.lorebookIds ||
            prior.diceIds != current.diceIds || prior.characterId != current.characterId ||
            prior.compression != current.compression || prior.collaborationOverride != current.collaborationOverride ||
            prior.subagents != current.subagents
        ) replyConflict()
        val cli = prior.cliSession
        if (cli != current.cliSession && cli?.copy(
                agyPendingTurn = current.cliSession?.agyPendingTurn, agyUnsettled = current.cliSession?.agyUnsettled.orEmpty(),
            ) != current.cliSession
        ) replyConflict()
        return prepared.copy(
            revision = current.revision, title = current.title, isPinned = current.isPinned, folderId = current.folderId,
            chatSuggestions = if (prior.chatSuggestions == prepared.chatSuggestions) current.chatSuggestions else prepared.chatSuggestions,
        )
    }

    private suspend fun forgetDeletedMessages(id: String, deleted: Set<Uuid>, retain: Boolean = false) {
        if (deleted.isEmpty()) return
        for (task in WorkArchive(database).forgetMessages(id, deleted, retain = retain)) {
            if (task.status != WorkStatus.COMPLETED && task.status != WorkStatus.STOPPED &&
                task.resumeStatus != WorkStatus.COMPLETED
            ) workLedger.invalidateHistory(task)
        }
    }

    private suspend fun executeFtsWritePlan(
        plan: FtsWritePlan,
        deferred: Boolean,
    ): Pair<Map<String, Map<String, PersistedFtsEntry>>?, Long> {
        val runtime = database.ftsRebuildRuntime
        val txFtsEpoch = runtime.baselineEpoch()
        val rebuildRunning = runtime.isRunning()
        val indexed = when (plan) {
            is FtsWritePlan.NewConversation -> {
                val conversationId = plan.conversation.id.toString()
                val directInsertSafe = !rebuildRunning &&
                    (!deferred ||
                        (plan.expectedFtsEpoch == txFtsEpoch &&
                            !messageFtsManager.hasAnyRowsForConversationSync(conversationId)))
                if (directInsertSafe) {
                    messageFtsManager.insertNewConversationSync(plan.conversation)
                } else {
                    messageFtsManager.indexConversationSync(plan.conversation)
                }
            }
            is FtsWritePlan.FullReconcile -> {
                messageFtsManager.indexConversationSync(plan.conversation)
            }
            is FtsWritePlan.Delta -> {
                val canUseCached = !plan.dirty &&
                    !rebuildRunning &&
                    plan.cachedFtsByNode != null &&
                    plan.cachedFtsEpoch == txFtsEpoch
                messageFtsManager.indexConversationDeltaSync(
                    conversationId = plan.conversationId,
                    changedNodes = plan.changedNodes,
                    removedNodeIds = plan.removedNodeIds,
                    currentFtsByNode = if (canUseCached) plan.cachedFtsByNode else null,
                    validNodeIds = plan.validNodeIds,
                )
            }
        }
        return (if (rebuildRunning) null else indexed) to txFtsEpoch
    }

    private fun isAgySearchReceiptCovered(afterToken: String, generation: Long, revision: Long): Boolean {
        if (afterToken.isBlank()) return true
        val sep = afterToken.indexOf(':')
        if (sep <= 0 || sep == afterToken.lastIndex) return false
        val pendingGen = afterToken.substring(0, sep).toLongOrNull() ?: return false
        val pendingRev = afterToken.substring(sep + 1).toLongOrNull() ?: return false
        return pendingGen < generation || (pendingGen == generation && pendingRev <= revision)
    }

    private suspend fun markPendingIndex(id: String, generation: Long, revision: Long) {
        val now = System.currentTimeMillis()
        database.operationReceiptDao().upsert(OperationReceiptEntity(
            operationId = "agy-search:$id", domain = "AGY_SEARCH", objectKey = id, phase = "PENDING",
            afterToken = "$generation:$revision", createdAt = now, updatedAt = now,
        ))
    }

    private suspend fun finishPendingIndex(
        id: String,
        expectedGeneration: Long? = null,
        expectedRevision: Long? = null,
        expectedReplyEpoch: Long? = null,
        plan: FtsWritePlan? = null,
    ): Pair<Map<String, Map<String, PersistedFtsEntry>>?, Long>? = try {
        database.withTransaction {
            val dao = database.operationReceiptDao()
            val pending = dao.get("agy-search:$id") ?: return@withTransaction null
            if (pending.domain != "AGY_SEARCH" || pending.phase != "PENDING") return@withTransaction null
            val expectedVersion = if (expectedGeneration != null && expectedRevision != null) {
                "$expectedGeneration:$expectedRevision"
            } else null
            if (expectedVersion != null && expectedVersion != pending.afterToken) return@withTransaction null
            val current = conversationDAO.getConversationById(id)
            if (current == null) {
                messageFtsManager.deleteConversationSync(id)
                dao.deleteByIds(listOf(pending.operationId))
                return@withTransaction null
            }
            val result: Pair<Map<String, Map<String, PersistedFtsEntry>>?, Long> = when {
                plan != null &&
                    current.generation == expectedGeneration &&
                    current.revision == expectedRevision &&
                    (expectedReplyEpoch == null || current.replyEpoch == expectedReplyEpoch) -> {
                    executeFtsWritePlan(plan, deferred = true)
                }
                else -> {
                    val snapshot = readConversation(id, seedBaseline = false)
                    if (snapshot == null) {
                        messageFtsManager.deleteConversationSync(id)
                        dao.deleteByIds(listOf(pending.operationId))
                        return@withTransaction null
                    }
                    if (isDirtyConversation(snapshot.id)) return@withTransaction null
                    val runtime = database.ftsRebuildRuntime
                    val txFtsEpoch = runtime.baselineEpoch()
                    val indexed = messageFtsManager.indexConversationSync(snapshot)
                    (if (runtime.isRunning()) null else indexed) to txFtsEpoch
                }
            }
            if (isAgySearchReceiptCovered(pending.afterToken, current.generation, current.revision)) {
                dao.deleteByIds(listOf(pending.operationId))
            }
            result
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Log.w(TAG, "Message search update deferred", error)
        null
    }

    private fun ConversationEntity.deletionStamp() = CliPrompts.hash(
        listOf(id, assistantId, createAt, generation, revision, checkNotNull(deletedAt), workspaceCwd, workspaceCwdScoped, workspaceSelection.orEmpty(), cliSession)
            .joinToString("\u0000")
    )

    private suspend fun clearAgyData(id: String, replacement: ConversationEntity? = null) {
        val store = revisions ?: return
        val owner = Uuid.parseOrNull(id)?.takeIf { it.toString() == id } ?: return
        // Recheck ownership while holding Room's writer lock. A later import may reuse this ID.
        database.withTransaction {
            if (conversationDAO.getConversationByIdIncludingDeleted(id) != replacement) return@withTransaction
            runCatching { agyProfiles?.delete(id) }
            runCatching { store.delete(owner) }
        }
    }

    internal suspend fun pendingRestore(chat: Conversation): String? {
        val receipt = database.operationReceiptDao().get("agy-restore:${chat.id}") ?: return null
        val row = conversationDAO.getConversationById(chat.id.toString()) ?: return null
        return receipt.afterToken.takeIf { row.generation == chat.generation &&
            receipt.beforeToken == "${row.generation}:${CliPrompts.hash(row.cliSession)}" }
    }

    internal suspend fun commitRestoredBinding(chat: Conversation, binding: String): Long = database.withTransaction {
        val id = chat.id.toString()
        val row = conversationDAO.getConversationById(id) ?: throw MutationConflictException("Conversation removed")
        val raw = JsonInstant.parseToJsonElement(row.cliSession) as JsonObject
        val updated = raw.toMutableMap()
        updated["localBinding"] = JsonPrimitive(binding)
        if (chat.cliSession?.agyRestoreStamp != null) updated["agyRestoreStamp"] = kotlinx.serialization.json.JsonNull
        if (conversationDAO.updateCliSessionIfCurrent(id, JsonObject(updated).toString(), chat.revision, chat.generation) != 1) {
            throw MutationConflictException("Conversation changed")
        }
        database.operationReceiptDao().deleteByIds(listOf("agy-restore:$id"))
        chat.revision + 1
    }

    private suspend fun rememberedOwner(
        deleted: ConversationEntity,
        reclaim: suspend (before: Conversation, nextGeneration: Long) -> String?,
    ): String? {
        val store = revisions ?: return null
        val prior = conversationEntityToConversation(deleted, emptyList())
        val cli = prior.cliSession ?: return null
        if (cli.agentId != CliAgent.AGY || cli.localBinding == null || cli.acpSessionId == null ||
            deleted.generation <= 0L || deleted.generation == Long.MAX_VALUE
        ) return null
        if (!withContext(Dispatchers.IO) { store.ownsDeletion(prior.id, deleted.deletionStamp()) }) return null
        val before = prior.copy(generation = prior.generation - 1, revision = prior.revision - 1, deletedAt = null)
        val binding = reclaim(before, deleted.generation + 1) ?: return null
        if (binding.isBlank() || binding == cli.localBinding) return null
        val raw = JsonInstant.parseToJsonElement(deleted.cliSession) as JsonObject
        return JsonObject(raw + ("localBinding" to JsonPrimitive(binding))).toString()
    }

    /**
     * 软删除（tombstone）：同事务置 deleted_at+generation+1、清 FTS、
     * 登记附件保留租约；文件由 sweeper 到期复查后删，Undo 窗口内可完整恢复。
     */
    suspend fun softDeleteConversation(
        conversationId: Uuid,
        expected: ConversationVersion? = null,
        operationId: String = "",
        retentionTtlMillis: Long = RETENTION_TTL_MILLIS,
        retainRelativePaths: List<String> = emptyList(),
        retainSourceUrls: Map<String, String> = emptyMap(),
        discardDocuments: Boolean = false,
        canDelete: ((Conversation) -> Boolean)? = null,
    ): Conversation = run {
        require(!discardDocuments || expected != null) { "Deleting documents requires a versioned conversation" }
        // Stop any running local background tasks and require confirmed exit before soft-deleting.
        // Terminal receipts and log files are intentionally retained until physical purge so undo preserves them.
        stopBackgroundTasksForConversation?.invoke(conversationId)
        val id = conversationId.toString()
        val (_, mySeq) = beginBaselineWrite(id)
        var restored: Conversation? = null
        try {
            database.withTransaction {
                val existing = conversationDAO.getConversationByIdIncludingDeleted(id)
                    ?: throw MutationConflictException("conversation $id not found")
                if (existing.deletedAt != null) {
                    throw MutationConflictException("conversation $id already deleted")
                }
                if (expected != null &&
                    (existing.revision != expected.revision || existing.generation != expected.generation)
                ) {
                    throw MutationConflictException(
                        "conversation $id soft-delete CAS failed (expected rev=${expected.revision}/gen=${expected.generation}, " +
                            "actual rev=${existing.revision}/gen=${existing.generation})"
                    )
                }
                if (canDelete != null && !canDelete(conversationEntityToConversation(existing, emptyList()))) {
                    throw MutationConflictException("Conversation $id changed or is no longer idle")
                }
                val urls = linkedSetOf<String>()
                val paths = retainRelativePaths.toMutableSet()
                var offset = 0
                while (true) {
                    val page = if (existing.hasReplyTails) messageNodeDAO.getOriginalNodesPaged(id, 16, offset)
                        else messageNodeDAO.getNodesOfConversationPaged(id, 16, offset)
                    for (row in page) {
                        if (FileFolders.UPLOAD !in row.messages) continue
                        extractReferencedUploadPathsFromMessages(row.messages).mapNotNullTo(paths, ::extractUploadRelativePath)
                        for (message in decodeStoredMessages(row.messages)) urls.addLocalFileUrls(message)
                    }
                    if (page.size < 16) break
                    offset += page.size
                }
                val sources = retainSourceUrls.toMutableMap()
                for (url in urls) extractUploadRelativePath(url)?.let { sources[it] = url }
                paths += sources.keys
                if (existing.hasInputs) {
                    for (uploads in database.operationReceiptDao().inputUploadsForChat(id)) {
                        JsonInstant.decodeFromString<List<String>>(uploads).mapNotNullTo(paths, ::extractUploadRelativePath)
                    }
                }
                val now = System.currentTimeMillis()
                check(
                    conversationDAO.markDeletedCas(
                        id = id,
                        expectedRevision = existing.revision,
                        expectedGeneration = existing.generation,
                        deletedAt = now,
                    ) == 1
                ) { "soft-delete CAS lost the row for $id" }
                database.operationReceiptDao().suspendInputs("conversation:$id", "CANCELLED", now)
                database.operationReceiptDao().clearInputs(id)
                if (discardDocuments) workLedger.forgetConversation(id, deleteVersions = true)
                else workLedger.freezeDeletedChat(id)
                messageFtsManager.deleteConversationSync(id)
                writeRetentionSync(
                    retentionEntries(
                        conversationId = id,
                        relativePaths = paths,
                        sourceUrls = sources,
                        reason = "conversation-soft-delete",
                        ttlMillis = retentionTtlMillis,
                    )
                )
                val deleted = conversationDAO.getConversationByIdIncludingDeleted(id)!!
                if (operationId.isNotBlank()) {
                    writeReceipt(operationId, id, "APPLIED", after = "${deleted.generation}:${deleted.revision}")
                }
                restored = conversationEntityToConversation(deleted, emptyList())
                if (restored?.cliSession?.agentId == CliAgent.AGY && revisions != null) {
                    // A failure here must never prevent ordinary deletion or later text recovery.
                    runCatching { revisions?.rememberDeletion(conversationId, deleted.deletionStamp()) }
                }
            }
        } finally {
            finishBaselineWrite(id, mySeq, committed = false, nextBaseline = null)
        }
        clearFreehand(id)
        restored!!
    }

    /** 从 tombstone 恢复（同 ID 换代、FTS 重建；附件在保留期内仍在）。 */
    suspend fun restoreConversation(
        conversationId: Uuid,
        expectedGeneration: Long? = null,
        operationId: String = "",
        reclaimAgy: (suspend (before: Conversation, nextGeneration: Long) -> String?)? = null,
    ): Conversation {
        val id = conversationId.toString()
        // Native file verification can take time. Do it before entering the restore
        // transaction and require the exact same tombstone again under the write lock.
        val candidate = if (reclaimAgy == null || revisions == null) null else {
            conversationDAO.getConversationByIdIncludingDeleted(id)?.takeIf {
                it.deletedAt != null && it.cliSession.isNotEmpty() &&
                    (expectedGeneration == null || expectedGeneration == it.generation)
            }
        }
        var retryStamp: String? = null
        val rebound = if (candidate == null || reclaimAgy == null) null else try {
            rememberedOwner(candidate, reclaimAgy)
        } catch (e: CancellationException) {
            throw e
        } catch (failure: Exception) {
            val transient = when (failure) {
                is java.io.FileNotFoundException, is java.nio.file.NoSuchFileException -> false
                is android.system.ErrnoException -> failure.errno != android.system.OsConstants.ENOENT
                is java.io.IOException, is android.database.sqlite.SQLiteException -> true
                else -> false
            }
            if (transient) retryStamp = candidate.deletionStamp()
            null
        }
        val (_, mySeq) = beginBaselineWrite(id)
        lateinit var restored: Conversation
        try {
            database.withTransaction {
                val existing = conversationDAO.getConversationByIdIncludingDeleted(id)
                    ?: throw MutationConflictException("conversation $id not found")
                if (existing.deletedAt == null) {
                    throw MutationConflictException("conversation $id is not deleted")
                }
                if (expectedGeneration != null && existing.generation != expectedGeneration) {
                    throw MutationConflictException(
                        "conversation $id restore CAS failed (generation ${existing.generation} != $expectedGeneration)"
                    )
                }
                val session = rebound?.takeIf { candidate == existing }
                if (candidate == existing && retryStamp != null) {
                    writeReceipt("agy-restore:$id", id, "PENDING",
                        before = "${existing.generation + 1}:${CliPrompts.hash(existing.cliSession)}",
                        after = checkNotNull(retryStamp))
                }
                check(conversationDAO.restoreDeletedCas(
                    id = id, expectedGeneration = existing.generation, restoredCli = session,
                ) == 1) {
                    "restore CAS lost the row for $id"
                }
                restored = checkNotNull(readConversation(id))
                // Undo retains the old choice; locked rows derive from their already-cleaned DB selection so deleted workspaces never resurrect.
                when (val sel = restored.workspaceSelection) {
                    is ChatWorkspaceSelection.Locked -> {
                        val ids = sel.ids.distinct()
                        writeWorkspaceBinding(
                            id,
                            restored.assistantId,
                            restored.generation,
                            WorkspaceBinding(
                                bindingId = "lock:${sel.changeId}",
                                workspaceId = ids.firstOrNull(),
                                extraWorkspaceIds = ids.drop(1),
                                locked = true,
                            ),
                        )
                    }
                    is ChatWorkspaceSelection.Unlocked -> {
                        workspaceBinding(restored.copy(generation = existing.generation - 1))?.let { binding ->
                            writeWorkspaceBinding(id, restored.assistantId, restored.generation, binding)
                        }
                    }
                    is ChatWorkspaceSelection.Corrupted -> Unit
                }
                if (restored.cliSession?.agentId == CliAgent.AGY) markPendingIndex(id, restored.generation, restored.revision)
                else messageFtsManager.indexConversationSync(restored)
                if (operationId.isNotBlank()) {
                    writeReceipt(operationId, id, "APPLIED", after = "${restored.generation}:${restored.revision}")
                }
            }
        } finally {
            finishBaselineWrite(id, mySeq, committed = false, nextBaseline = null)
        }
        if (restored.cliSession?.agentId == CliAgent.AGY) finishPendingIndex(id)
        return restored
    }

    internal suspend fun expireMessageDeletions(now: Long = System.currentTimeMillis()) {
        val receipts = database.operationReceiptDao()
        val logs = hashSetOf<String>()
        val codemode = hashSetOf<String>()
        for (receipt in receipts.expiredMessageDeletions(now)) {
            database.withTransaction {
                val key = receipt.operationId
                if (receipts.get(key) != receipt) return@withTransaction
                val token = key.substringAfterLast(':')
                val id = receipt.objectKey.removePrefix("conversation:")
                val chatId = Uuid.parse(id)
                val ref = receipts.get("$key:refs")
                val removed = ref?.let { JsonInstant.decodeFromString<ReplyPaths.References>(it.afterToken) }
                val deleted = removed?.affected.orEmpty().toMutableSet()
                logs += removed?.subagentLogs.orEmpty()
                codemode += removed?.codemodeLogs.orEmpty()
                val tails = messageNodeDAO.tails(id).filter { it.undoToken == token }.associateBy { it.tailId }.toMutableMap()
                val members = messageNodeDAO.members(id).groupBy { it.tailId }
                val urls = linkedSetOf<String>()
                // Drop the deepest owners first. Never detach a membership before the original is gone.
                while (tails.isNotEmpty()) {
                    val anchors = tails.values.mapTo(hashSetOf()) { it.anchorNodeId }
                    val leaves = tails.values.filter { tail -> members[tail.tailId].orEmpty().none { it.nodeId in anchors } }
                    if (leaves.isEmpty()) replyConflict()
                    for (tail in leaves) {
                        val count = tail.parkedCount ?: 0
                        val rows = members[tail.tailId].orEmpty()
                        if (tail.expiresAt != receipt.afterToken.substringAfter(':').toLong() || count != rows.size) replyConflict()
                        var offset = 0
                        while (offset < count) {
                            val page = messageNodeDAO.getTailNodesPaged(id, tail.tailId, NODE_BATCH_ROWS, offset)
                            if (page.isEmpty()) replyConflict()
                            for (row in page) {
                                if (rows[offset].nodeId != row.id || rows[offset].ordinal != offset) replyConflict()
                                for (message in decodeStoredMessages(row.messages)) {
                                    urls.addLocalFileUrls(message)
                                    deleted.add(message.id)
                                }
                                logs.addAll(extractSubagentLogNamesFromMessages(row.messages))
                                codemode.addAll(CodemodeRunLogStore.extractFileNamesFromRawJson(row.messages))
                                offset++
                            }
                        }
                        if (messageNodeDAO.deleteTailNodes(id, tail.tailId) != count ||
                            messageNodeDAO.deleteMembers(id, tail.tailId) != count ||
                            messageNodeDAO.deleteTail(id, tail.tailId) != 1
                        ) replyConflict()
                        tails.remove(tail.tailId)
                    }
                }
                writeRetentionSync(retentionForReleasedFiles(chatId, urls, "message-delete"))
                if (deleted.isNotEmpty()) {
                    favoriteDAO.deleteOrphanNodeFavorites()
                    var offset = 0
                    while (deleted.isNotEmpty()) {
                        val rows = messageNodeDAO.getOriginalNodesPaged(id, 16, offset)
                        for (row in rows) decodeStoredMessages(row.messages).forEach { deleted.remove(it.id) }
                        if (rows.size < 16) break
                        offset += rows.size
                    }
                    forgetDeletedMessages(id, deleted)
                }
                receipts.deleteByIds(listOf(key, "$key:refs"))
            }
        }
        if (!database.inTransaction()) {
            if (logs.isNotEmpty()) cleanupOrphanSubagentLogs(logs)
            if (codemode.isNotEmpty()) cleanupOrphanCodemodeLogs(codemode)
        }
    }

    /**
     * 删除的会话在附件保留期（[RETENTION_TTL_MILLIS]）内可撤销恢复；超过保留期的物理删除。
     * 启动维护时调用。
     */
    suspend fun purgeExpiredDeletedConversations(now: Long = System.currentTimeMillis(), cleanBefore: Long = 0L): Int {
        val store = revisions
        if (store != null && !database.inTransaction()) {
            expireMessageDeletions(now)
            val owners = withContext(Dispatchers.IO) {
                runCatching { store.storedIds() }.getOrDefault(emptyList())
            }
            for (id in owners) {
                val row = conversationDAO.getConversationByIdIncludingDeleted(id)
                if (row == null) clearAgyData(id)
                else if (cleanBefore > 0L && row.deletedAt == null) withContext(Dispatchers.IO) {
                    val current = conversationEntityToConversation(row, emptyList())
                    if (row.cliSession.isNotEmpty() && current.cliSession == null) return@withContext
                    store.prune(current.id, current.cliSession, emptySet(), cleanBefore, retainedReplySources(current.id))
                }
            }
        }
        val cutoff = now - RETENTION_TTL_MILLIS
        if (!conversationDAO.hasExpiredDeletedConversations(cutoff)) {
            if (conversationDAO.hasOrphanNodeFavorites()) {
                favoriteDAO.deleteOrphanNodeFavorites()
            }
            return 0
        }
        var purged = 0
        var expiredIds: List<String> = emptyList()
        var candidateLogs: Set<String> = emptySet()
        var candidateCodemodeLogs: Set<String> = emptySet()
        val writeTokens = mutableListOf<Pair<String, Long>>()
        try {
            database.withTransaction {
                expiredIds = conversationDAO.getExpiredDeletedConversationIds(cutoff)
                for (id in expiredIds) {
                    val (_, seq) = beginBaselineWrite(id)
                    writeTokens.add(id to seq)
                    workLedger.forgetConversation(id)
                }
                if (expiredIds.isNotEmpty()) {
                    candidateLogs = collectSubagentLogNames(expiredIds)
                    candidateCodemodeLogs = collectCodemodeLogNames(expiredIds)
                    expiredIds.flatMap { listOf("workspace-binding:$it", "agy-restore:$it") }
                        .chunked(SQL_IN_CHUNK).forEach { database.operationReceiptDao().deleteByIds(it) }
                    expiredIds.chunked(SQL_IN_CHUNK).forEach {
                        database.operationReceiptDao().deleteByDomainAndObjects(
                            me.rerere.rikkihub.service.BACKGROUND_SHELL_RECEIPT_DOMAIN,
                            it,
                        )
                    }
                }
                purged = conversationDAO.purgeDeletedBefore(cutoff)
                favoriteDAO.deleteOrphanNodeFavorites()
            }
        } finally {
            for ((id, seq) in writeTokens) {
                finishBaselineWrite(id, seq, committed = false, nextBaseline = null)
            }
        }
        for (id in expiredIds) {
            dirtyConversationIds.remove(id)
            dirtyNodeSignatures.remove(id)
        }
        if (!database.inTransaction()) {
            me.rerere.rikkihub.service.ContextJournal.purge(expiredIds)
            expiredIds.forEach { id ->
                forgetLocalChatData(id)
                runCatching { purgeBackgroundTasksForConversation?.invoke(id) }
            }
            cleanupCompanionMaterials(expiredIds)
            for (id in expiredIds) clearAgyData(id)
            if (candidateLogs.isNotEmpty()) cleanupOrphanSubagentLogs(candidateLogs)
            if (candidateCodemodeLogs.isNotEmpty()) cleanupOrphanCodemodeLogs(candidateCodemodeLogs)
        }
        return purged
    }

    /** 物理删除一个已软删除的会话；活跃或不存在的 ID 不受影响。 */
    internal suspend fun purgeDeletedConversation(conversationId: Uuid) {
        val id = conversationId.toString()
        val (_, mySeq) = beginBaselineWrite(id)
        var candidateLogs: Set<String> = emptySet()
        var candidateCodemodeLogs: Set<String> = emptySet()
        try {
            database.withTransaction {
                val entity = conversationDAO.getConversationByIdIncludingDeleted(id) ?: return@withTransaction
                if (entity.deletedAt != null) {
                    candidateLogs = collectSubagentLogNames(listOf(id))
                    candidateCodemodeLogs = collectCodemodeLogNames(listOf(id))
                    workLedger.forgetConversation(id)
                    database.operationReceiptDao().deleteByIds(listOf("workspace-binding:$id", "agy-restore:$id"))
                    database.operationReceiptDao().deleteByDomainAndObject(
                        me.rerere.rikkihub.service.BACKGROUND_SHELL_RECEIPT_DOMAIN,
                        id,
                    )
                    conversationDAO.delete(entity)
                    messageFtsManager.deleteConversationSync(id)
                    favoriteDAO.deleteOrphanNodeFavorites()
                }
            }
        } finally {
            finishBaselineWrite(id, mySeq, committed = false, nextBaseline = null)
        }
        dirtyConversationIds.remove(id)
        dirtyNodeSignatures.remove(id)
        if (!database.inTransaction()) {
            if (conversationDAO.getConversationByIdIncludingDeleted(id) == null) {
                me.rerere.rikkihub.service.ContextJournal.purge(listOf(id))
                forgetLocalChatData(id)
                runCatching { purgeBackgroundTasksForConversation?.invoke(id) }
                clearAgyData(id)
            }
            cleanupCompanionMaterials(listOf(id))
            if (candidateLogs.isNotEmpty()) cleanupOrphanSubagentLogs(candidateLogs)
            if (candidateCodemodeLogs.isNotEmpty()) cleanupOrphanCodemodeLogs(candidateCodemodeLogs)
        }
    }

    private suspend fun cleanupCompanionMaterials(ids: List<String>) = withContext(Dispatchers.IO) {
        val materials = me.rerere.rikkihub.data.board.CompanionMaterials(filesManager.filesDir())
        for (id in ids) {
            val folder = materials.directory(id)
            if (folder.exists() && conversationDAO.getConversationByIdIncludingDeleted(id) == null) {
                me.rerere.workspace.WorkspaceSafeDelete.deleteTreeNoFollow(folder)
            }
        }
    }

    private suspend fun collectSubagentLogNames(conversationIds: List<String>): Set<String> {
        if (conversationIds.isEmpty()) return emptySet()
        val names = LinkedHashSet<String>()
        for (chunk in conversationIds.chunked(SQL_IN_CHUNK)) {
            val messagesList = readNodePageOrSkip(
                read = { messageNodeDAO.getSubagentReferencingMessages(chunk) },
                onSkip = { e ->
                    Log.w(TAG, "collectSubagentLogNames: oversized batch, falling back per node", e)
                },
            )
            if (messagesList != null) {
                for (messages in messagesList) {
                    names.addAll(extractSubagentLogNamesFromMessages(messages))
                }
            } else {
                for (conversationId in chunk) {
                    var offset = 0
                    val pageSize = 64
                    while (true) {
                        val ids = readNodePageOrSkip(
                            read = { messageNodeDAO.getOriginalNodeIdsPaged(conversationId, pageSize, offset) },
                            onSkip = { _ -> },
                        ) ?: break
                        if (ids.isEmpty()) break
                        for (nodeId in ids) {
                            val node = readSingleNodeOrSkip(
                                read = { messageNodeDAO.getOriginalNodeById(conversationId, nodeId) },
                                onSkip = { _ -> },
                            )
                            if (node != null) {
                                names.addAll(extractSubagentLogNamesFromMessages(node.messages))
                            }
                        }
                        offset += ids.size
                        if (ids.size < pageSize) break
                    }
                }
            }
        }
        return names
    }

    private suspend fun pendingDeletionLogs(): Set<String>? {
        if (revisions == null) return emptySet()
        val receipts = database.operationReceiptDao()
        return try {
            buildSet {
                for (receipt in receipts.expiredMessageDeletions(Long.MAX_VALUE)) {
                    val ref = receipts.get("${receipt.operationId}:refs") ?: continue
                    val removed = JsonInstant.decodeFromString<ReplyPaths.References>(ref.afterToken)
                    addAll(removed.subagentLogs)
                    addAll(removed.codemodeLogs)
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Log.w(TAG, "Keeping logs while deletion references are unavailable", error)
            null
        }
    }

    private suspend fun cleanupOrphanSubagentLogs(candidateNames: Set<String>) {
        if (candidateNames.isEmpty()) return
        val dir = File(filesManager.filesDir(), FileFolders.SUBAGENT_RUNS)
        if (!dir.isDirectory) return
        val retainedLogs = pendingDeletionLogs() ?: return
        for (name in candidateNames) {
            if (name in retainedLogs || !SUBAGENT_LOG_NAME_GUARD.matches(name)) continue
            val stillReferenced = try {
                messageNodeDAO.hasRawFileReference("/subagent_runs/$name")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "cleanupOrphanSubagentLogs: reference check failed for $name", e)
                true
            }
            if (!stillReferenced) {
                runCatching { File(dir, name).delete() }
            }
        }
    }

    private suspend fun collectCodemodeLogNames(conversationIds: List<String>): Set<String> {
        if (conversationIds.isEmpty()) return emptySet()
        val names = LinkedHashSet<String>()
        for (chunk in conversationIds.chunked(SQL_IN_CHUNK)) {
            val messagesList = readNodePageOrSkip(
                read = { messageNodeDAO.getCodemodeReferencingMessages(chunk) },
                onSkip = { e ->
                    Log.w(TAG, "collectCodemodeLogNames: oversized batch, skipping", e)
                },
            )
            if (messagesList != null) {
                for (messages in messagesList) {
                    names.addAll(CodemodeRunLogStore.extractFileNamesFromRawJson(messages))
                }
            }
        }
        return names
    }

    private suspend fun cleanupOrphanCodemodeLogs(candidateNames: Set<String>) {
        if (candidateNames.isEmpty()) return
        val dir = CodemodeRunLogStore.runsDir(filesManager.filesDir())
        if (!dir.isDirectory) return
        val activeRunIds = CodemodeRunLogStore.activeRunIds
        val retainedLogs = pendingDeletionLogs() ?: return
        for (name in candidateNames) {
            if (name in retainedLogs || !CodemodeRunLogStore.isValidLogFileName(name)) continue
            val stem = name.substringBefore('.')
            if (stem in activeRunIds) continue
            val stillReferenced = try {
                messageNodeDAO.hasRawFileReference("/${FileFolders.CODEMODE_RUNS}/$name")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "cleanupOrphanCodemodeLogs: reference check failed for $name (fail-closed)", e)
                true
            }
            if (!stillReferenced) {
                runCatching { File(dir, name).delete() }
            }
        }
    }

    /** 冷启动孤儿清扫：仅在无 dirty 会话、未在运行且数据库引用检查明确返回 false（fail-closed）时才删除。 */
    suspend fun sweepOrphanCodemodeLogs() {
        if (dirtyConversationIds.isNotEmpty()) return
        val dir = CodemodeRunLogStore.runsDir(filesManager.filesDir())
        if (!dir.isDirectory) return
        val candidates = dir.listFiles()?.mapNotNullTo(LinkedHashSet()) { file ->
            file.name.takeIf {
                file.isFile && CodemodeRunLogStore.isValidLogFileName(it) &&
                    it.substringBefore('.') !in CodemodeRunLogStore.activeRunIds
            }
        } ?: return
        // 只排除原文中确实命中的文件。未命中、片段不完整或预筛失败时仍逐个查库确认。
        if (candidates.size >= 8) {
            val pageSize = minOf(64, candidates.size)
            var after = 0L
            try {
                while (candidates.isNotEmpty()) {
                    val rows = messageNodeDAO.getActiveCodemodeReferenceSnippets(after, pageSize)
                    for (row in rows) {
                        for (name in CodemodeRunLogStore.extractFileNamesFromRawJson(row.messages)) {
                            if (name in candidates && row.messages.contains("/${FileFolders.CODEMODE_RUNS}/$name")) {
                                candidates.remove(name)
                            }
                        }
                    }
                    if (rows.size < pageSize) break
                    after = rows.last().rowId
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Codemode reference scan failed, checking remaining files individually", e)
            }
        }
        if (dirtyConversationIds.isEmpty()) cleanupOrphanCodemodeLogs(candidates)
    }

    /**
     * 会话删除：**不再即时删文件**——转 tombstone + 附件保留租约；
     * 到期由 [retentionSweep] 复查引用后统一删盘。删除事件仍即时广播（保活/UI）。
     */
    suspend fun deleteConversation(
        conversation: Conversation,
        expected: ConversationVersion? = null,
        discardDocuments: Boolean = false,
        canDelete: ((Conversation) -> Boolean)? = null,
    ) {
        val selection = expected ?: if (discardDocuments) {
            ConversationVersion(0, conversation.generation, conversation.revision)
        } else null
        try {
            softDeleteConversation(
                conversationId = conversation.id,
                expected = selection,
                discardDocuments = discardDocuments,
                canDelete = canDelete,
            )
        } catch (e: MutationConflictException) {
            if (selection != null) throw e
            // 幂等：行不存在/已是 tombstone 均视为已删除，不重复报错。
            if (e.message?.contains("already deleted") == true ||
                e.message?.contains("not found") == true
            ) {
                dirtyConversationIds.remove(conversation.id.toString())
                dirtyNodeSignatures.remove(conversation.id.toString())
                return
            }
            throw e
        }
        dirtyConversationIds.remove(conversation.id.toString())
        dirtyNodeSignatures.remove(conversation.id.toString())
        _deletedConversationIds.tryEmit(conversation.id)
    }

    /** 删除并同时登记其附件的持久保留租约（同一事务）。 */
    suspend fun deleteConversationRetainingFiles(
        conversation: Conversation,
        retainRelativePaths: List<String>,
        retainSourceUrls: Map<String, String>,
        operationId: String = "",
    ) {
        softDeleteConversation(
            conversationId = conversation.id,
            operationId = operationId,
            retainRelativePaths = retainRelativePaths,
            retainSourceUrls = retainSourceUrls,
        )
        dirtyConversationIds.remove(conversation.id.toString())
        dirtyNodeSignatures.remove(conversation.id.toString())
        _deletedConversationIds.tryEmit(conversation.id)
    }

    internal suspend fun pendingAgyChats() = conversationDAO.pendingAgyChats().map(Uuid::parse)

    internal suspend fun queuedAgyRequests(before: Long) = database.operationReceiptDao().queuedAgyRequests(before)

    val indexRebuild: StateFlow<IndexRebuildState>
        get() = database.ftsRebuildRuntime.state

    suspend fun loadIndexRebuildState() {
        val runtime = database.ftsRebuildRuntime
        val seenEpoch = synchronized(runtime.lock) {
            if (runtime.activeRun != null) return
            runtime.stateEpoch
        }
        val receipt = withContext(Dispatchers.IO) {
            database.operationReceiptDao().get(FTS_REBUILD_RECEIPT_ID)
        }
        val incomplete = receipt != null &&
            receipt.domain == FTS_REBUILD_RECEIPT_DOMAIN &&
            receipt.phase == FTS_REBUILD_PHASE_INCOMPLETE
        synchronized(runtime.lock) {
            if (runtime.activeRun != null || runtime.stateEpoch != seenEpoch) return
            val current = runtime.state.value
            if (current.incomplete != incomplete) {
                runtime.state.value = current.copy(incomplete = incomplete)
            }
        }
    }

    suspend fun searchMessages(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        assistantId: Uuid? = null,
        offset: Int = 0,
        limit: Int = DEFAULT_SEARCH_LIMIT,
    ): List<MessageSearchResult> {
        for (id in database.operationReceiptDao().pendingSearchIndexes()) finishPendingIndex(id)
        return messageFtsManager.search(keyword, sort, assistantId?.let { listOf(it.toString()) }, offset, limit)
    }

    /** 只在 [assistantIds] 这些助手的对话里搜索 */
    suspend fun searchMessagesOfAssistants(
        keyword: String,
        assistantIds: Set<Uuid>,
        offset: Int = 0,
        limit: Int = DEFAULT_SEARCH_LIMIT,
    ): List<MessageSearchResult> {
        for (id in database.operationReceiptDao().pendingSearchIndexes()) finishPendingIndex(id)
        return messageFtsManager.search(keyword, MessageSearchSort.RELEVANCE, assistantIds.map { it.toString() }, offset, limit)
    }

    // The index covers every readable version. Model results must be rebuilt from the live selection.
    internal suspend fun modelSearchHits(
        hits: List<MessageSearchResult>,
        query: String = "",
        prefix: Conversation? = null,
        assistants: Set<Uuid>? = null,
    ): List<MessageSearchResult> {
        val terms = query.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
        val found = mutableMapOf<MessageSearchResult, String>()
        for ((id, group) in hits.groupBy { it.conversationId }) {
            val chat = readConversation(id) ?: continue
            if (isDirtyConversation(chat.id)) continue
            if (assistants != null && chat.assistantId !in assistants) continue
            val limit = prefix?.takeIf { it.id == chat.id }
            if (limit != null && (limit.assistantId != chat.assistantId || limit.generation != chat.generation ||
                    limit.replyEpoch != chat.replyEpoch)) continue
            val active = chat.messageNodes.associateBy { it.id.toString() }
            val messages = (limit ?: chat).effectiveHistory().associateBy { it.id.toString() }
            for (hit in group) {
                val selected = active[hit.nodeId]?.currentMessage ?: continue
                val message = messages[hit.messageId] ?: continue
                if (selected.id != message.id || message.parts.any { it.isProjectPart() }) continue
                val text = message.extractFtsText()
                if (text.isBlank()) continue
                val first = terms.minOfOrNull { text.indexOf(it, ignoreCase = true) } ?: 0
                if (first < 0) continue
                val start = (first - 80).coerceAtLeast(0)
                val end = (start + 240).coerceAtMost(text.length)
                found[hit] = text.substring(start, end)
            }
        }
        return hits.mapNotNull { hit -> found[hit]?.let { hit.copy(snippet = it) } }
    }

    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) {
        val runtime = database.ftsRebuildRuntime
        var myRun: CompletableDeferred<Unit>? = null
        val existingRun = synchronized(runtime.lock) {
            val active = runtime.activeRun
            if (active != null) {
                active
            } else {
                val created = CompletableDeferred<Unit>()
                runtime.activeRun = created
                runtime.stateEpoch++
                runtime.state.value = IndexRebuildState(
                    running = true,
                    current = 0,
                    total = 0,
                    skipped = 0,
                    incomplete = true,
                )
                myRun = created
                null
            }
        }
        if (existingRun != null) {
            existingRun.await()
            return
        }

        var completed = 0
        var total = 0
        var skipped = 0
        var cleanlyFinished = false
        try {
            clearBaselines()
            // 先于任何索引变更写入持久化未完成标记，仅在全部完成且零跳过时清除。
            database.withTransaction {
                val now = System.currentTimeMillis()
                database.operationReceiptDao().upsert(
                    OperationReceiptEntity(
                        operationId = FTS_REBUILD_RECEIPT_ID,
                        domain = FTS_REBUILD_RECEIPT_DOMAIN,
                        objectKey = FTS_REBUILD_OBJECT_KEY,
                        phase = FTS_REBUILD_PHASE_INCOMPLETE,
                        createdAt = now,
                        updatedAt = now,
                    )
                )
                currentCoroutineContext().ensureActive()
            }
            database.withTransaction {
                messageFtsManager.repairRowIdMappingsSync()
                runtime.bumpBaselineEpoch()
                currentCoroutineContext().ensureActive()
            }

            val planIds = conversationDAO.getAllIds()
            total = planIds.size
            synchronized(runtime.lock) {
                runtime.stateEpoch++
                runtime.state.value = IndexRebuildState(
                    running = true,
                    current = 0,
                    total = total,
                    skipped = 0,
                    incomplete = true,
                )
            }

            for (id in planIds) {
                currentCoroutineContext().ensureActive()
                var conversationSkipped = false
                try {
                    database.withTransaction {
                        val conversation = readConversation(id, seedBaseline = false)
                        if (conversation == null) {
                            messageFtsManager.deleteConversationSync(id)
                            runtime.bumpBaselineEpoch()
                        } else if (isDirtyConversation(conversation.id)) {
                            conversationSkipped = true
                        } else {
                            messageFtsManager.rebuildConversationSync(conversation)
                            runtime.bumpBaselineEpoch()
                            val receipts = database.operationReceiptDao()
                            val pending = receipts.get("agy-search:$id")
                            if (pending != null &&
                                pending.domain == "AGY_SEARCH" &&
                                pending.phase == "PENDING" &&
                                isAgySearchReceiptCovered(pending.afterToken, conversation.generation, conversation.revision)
                            ) {
                                receipts.delete(pending.operationId)
                            }
                        }
                        currentCoroutineContext().ensureActive()
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    Log.w(TAG, "rebuildAllIndexes: skipped conversation $id", error)
                    conversationSkipped = true
                }
                completed++
                if (conversationSkipped) skipped++
                synchronized(runtime.lock) {
                    runtime.stateEpoch++
                    runtime.state.value = IndexRebuildState(
                        running = true,
                        current = completed,
                        total = total,
                        skipped = skipped,
                        incomplete = true,
                    )
                }
                onProgress(completed, total)
                currentCoroutineContext().ensureActive()
            }

            database.withTransaction {
                messageFtsManager.cleanupOrphanRowsSync()
                runtime.bumpBaselineEpoch()
                currentCoroutineContext().ensureActive()
                if (skipped == 0) {
                    database.operationReceiptDao().delete(FTS_REBUILD_RECEIPT_ID)
                }
                currentCoroutineContext().ensureActive()
            }
            cleanlyFinished = (skipped == 0)
        } finally {
            clearBaselines()
            synchronized(runtime.lock) {
                runtime.stateEpoch++
                runtime.state.value = IndexRebuildState(
                    running = false,
                    current = completed,
                    total = total,
                    skipped = skipped,
                    incomplete = !cleanlyFinished,
                )
                if (runtime.activeRun === myRun) {
                    runtime.activeRun = null
                }
            }
            myRun?.complete(Unit)
        }
    }

    suspend fun deleteConversationOfAssistant(assistantId: Uuid) {
        getConversationsOfAssistant(assistantId).first().forEach { conversation ->
            deleteConversation(conversation)
        }
    }

    /** 损坏或不是 JSON 对象时当作没有酒馆状态，不让一条会话因此打不开。 */
    private fun decodeTavernMetadata(raw: String): JsonObject =
        runCatching { JsonInstant.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())

    fun conversationToConversationEntity(conversation: Conversation): ConversationEntity {
        require(conversation.messageNodes.none { it.messages.any { message -> message.hasBase64Part() } })
        return ConversationEntity(
            id = conversation.id.toString(),
            title = conversation.title,
            nodes = "[]",  // nodes 现在存储在单独的表中
            createAt = conversation.createAt.toEpochMilli(),
            updateAt = conversation.updateAt.toEpochMilli(),
            assistantId = conversation.assistantId.toString(),
            chatSuggestions = JsonInstant.encodeToString(conversation.chatSuggestions),
            isPinned = conversation.isPinned,
            customSystemPrompt = conversation.customSystemPrompt ?: "",
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
            diceIds = JsonInstant.encodeToString(conversation.diceIds),
            workspaceCwd = conversation.workspaceCwd ?: "",
            workspaceCwdScoped = conversation.workspaceCwdScoped,
            folderId = conversation.folderId?.toString() ?: "",
            tavernMetadata = JsonInstant.encodeToString(conversation.tavernMetadata),
            characterId = conversation.characterId?.toString() ?: "",
            cliSession = conversation.cliSession?.let { JsonInstant.encodeToString(it) }.orEmpty(),
            compression = conversation.compression?.takeUnless { it.isEmpty }?.let { JsonInstant.encodeToString(it) }.orEmpty(),
            collaborationOverride = encodeCollaboration(conversation.collaborationOverride, conversation.subagents),
            replyEpoch = conversation.replyEpoch,
            workspaceSelection = encodeWorkspaceSelectionColumn(conversation.workspaceSelection),
        )
    }

    fun conversationEntityToConversation(
        conversationEntity: ConversationEntity,
        messageNodes: List<MessageNode>
    ): Conversation {
        val collaboration = decodeCollaboration(conversationEntity.collaborationOverride)
        return Conversation(
            id = Uuid.parse(conversationEntity.id),
            title = conversationEntity.title,
            messageNodes = messageNodes.filter { it.messages.isNotEmpty() },
            createAt = Instant.ofEpochMilli(conversationEntity.createAt),
            updateAt = Instant.ofEpochMilli(conversationEntity.updateAt),
            assistantId = Uuid.parse(conversationEntity.assistantId),
            chatSuggestions = JsonInstant.decodeFromString(conversationEntity.chatSuggestions),
            isPinned = conversationEntity.isPinned,
            customSystemPrompt = conversationEntity.customSystemPrompt.ifEmpty { null },
            modeInjectionIds = JsonInstant.decodeFromString(conversationEntity.modeInjectionIds),
            lorebookIds = JsonInstant.decodeFromString(conversationEntity.lorebookIds),
            diceIds = JsonInstant.decodeFromString(conversationEntity.diceIds),
            workspaceCwd = conversationEntity.workspaceCwd.ifEmpty { null },
            workspaceCwdScoped = conversationEntity.workspaceCwdScoped,
            workspaceSelection = decodeWorkspaceSelectionColumn(conversationEntity.workspaceSelection),
            folderId = conversationEntity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
            tavernMetadata = decodeTavernMetadata(conversationEntity.tavernMetadata),
            characterId = conversationEntity.characterId.ifEmpty { null }?.let { runCatching { Uuid.parse(it) }.getOrNull() },
            cliSession = conversationEntity.cliSession.ifEmpty { null }?.let {
                runCatching { JsonInstant.decodeFromString<ConversationCliSession>(it) }.getOrNull()
            },
            compression = conversationEntity.compression.ifEmpty { null }?.let {
                runCatching { JsonInstant.decodeFromString<me.rerere.rikkihub.data.ai.ConversationCompressionOverride>(it) }.getOrNull()
            },
            collaborationOverride = collaboration.config,
            subagents = collaboration.subagents,
            revision = conversationEntity.revision,
            generation = conversationEntity.generation,
            replyEpoch = conversationEntity.replyEpoch,
            deletedAt = conversationEntity.deletedAt,
        )
    }

    fun getPinnedConversations(): Flow<List<Conversation>> {
        return conversationDAO
            .getPinnedConversations()
            .map { list ->
                list.map { entity ->
                    conversationSummaryToConversation(entity)
                }
            }
    }

    suspend fun updatePinStatus(conversationId: Uuid, isPinned: Boolean) {
        conversationDAO.updatePinStatus(conversationId.toString(), isPinned)
    }

    /** Moving between assistants atomically clears the old assistant's folder; nodes are untouched. */
    suspend fun updateConversationAssistant(conversationId: Uuid, assistantId: Uuid) {
        val id = conversationId.toString()
        database.withTransaction {
            val current = conversationDAO.getLightConversationsByIds(listOf(id)).singleOrNull() ?: return@withTransaction
            conversationDAO.updateAssistant(id, assistantId.toString())
            database.operationReceiptDao().suspendInputs("conversation:$id", "HELD", System.currentTimeMillis())
            if (current.assistantId != assistantId.toString()) adoptWorkspaceBinding(id, assistantId, current.generation)
        }
    }

    /**
     * Atomically updates assistant binding and, when the workspace changes, resets workspace-scoped
     * fields and CLI session state in a single transaction.
     */
    suspend fun updateConversationAssistantAndCli(
        conversationId: Uuid,
        assistantId: Uuid,
        resetWorkspaceFields: Boolean,
        workspaceCwd: String? = null,
        workspaceCwdScoped: Boolean = true,
        cliSession: ConversationCliSession? = null,
        updateCliSession: Boolean = resetWorkspaceFields,
    ) {
        val id = conversationId.toString()
        database.withTransaction {
            updateConversationAssistant(conversationId, assistantId)
            if (resetWorkspaceFields) {
                conversationDAO.updateWorkspaceCwd(id, workspaceCwd ?: "")
                conversationDAO.updateWorkspaceCwdScoped(id, workspaceCwdScoped)
            }
            if (updateCliSession) {
                conversationDAO.updateCliSession(
                    id = id,
                    cliSession = cliSession?.let { JsonInstant.encodeToString(it) }.orEmpty(),
                )
            }
        }
    }

    /**
     * 单列更新会话标题，避免整行 + 节点重建。
     */
    suspend fun updateTitle(conversationId: Uuid, title: String) {
        conversationDAO.updateTitle(conversationId.toString(), title)
    }

    suspend fun updateTitleIfUnchanged(
        conversationId: Uuid,
        expectedGeneration: Long,
        expectedTitle: String,
        title: String,
        expectedRevision: Long? = null,
    ): Boolean = conversationDAO.updateTitleIfUnchanged(
        id = conversationId.toString(),
        expectedGeneration = expectedGeneration,
        expectedTitle = expectedTitle,
        title = title,
        expectedRevision = expectedRevision,
    ) == 1

    /**
     * 单列更新会话的聊天建议，避免整行 + 节点重建。
     */
    suspend fun updateChatSuggestions(conversationId: Uuid, chatSuggestions: List<String>) {
        conversationDAO.updateChatSuggestions(
            id = conversationId.toString(),
            chatSuggestions = JsonInstant.encodeToString(chatSuggestions),
        )
    }

    /**
     * 单列更新会话的模式注入 / Lorebook 绑定。
     */
    suspend fun updateInjectionIds(
        conversationId: Uuid,
        modeInjectionIds: Set<Uuid>,
        lorebookIds: Set<Uuid>,
        diceIds: Set<Uuid>,
    ) {
        conversationDAO.updateInjectionIds(
            id = conversationId.toString(),
            modeInjectionIds = JsonInstant.encodeToString(modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(lorebookIds),
            diceIds = JsonInstant.encodeToString(diceIds),
        )
    }

    /**
     * 单列更新某个消息节点当前选中的消息分支下标。
     */
    suspend fun updateNodeSelectIndex(
        conversationId: Uuid,
        nodeId: Uuid,
        index: Int,
        invalidatedAttachedId: Uuid? = null,
    ) {
        val id = conversationId.toString()
        val targetNodeId = nodeId.toString()
        val (prevBaseline, mySeq) = beginBaselineWrite(id)
        var committed = false
        var nextBaseline: PersistedConversationBaseline? = null
        try {
            val selection = database.withTransaction {
                val row = conversationDAO.getConversationById(id) ?: replyConflict()
                if (row.hasReplyTails || row.replyEpoch != 0L || row.hasInputs) {
                    val chat = readConversation(id) ?: replyConflict()
                    val node = chat.messageNodes.firstOrNull { it.id == nodeId } ?: replyConflict()
                    val target = node.messages.getOrNull(index) ?: replyConflict()
                    return@withTransaction planReplyChange(chat, ReplyPoint(
                        conversationId, chat.generation, chat.replyEpoch, chat.assistantId,
                        null, null, nodeId, node.currentMessage.id, target.id, chat.replyPathStamp,
                    ))
                }
                messageNodeDAO.updateSelectIndex(id, targetNodeId, index)
                if (invalidatedAttachedId != null) chatSends.cancelAttachedInTransaction(conversationId, setOf(invalidatedAttachedId))
                null
            }
            if (selection != null) {
                commitReplyChange(selection, selection.target, invalidatedAttachedIds = setOfNotNull(invalidatedAttachedId))
                return
            }
            if (prevBaseline != null) {
                val prevSig = prevBaseline.nodes[targetNodeId]
                if (prevSig != null) {
                    val updatedNodes = LinkedHashMap(prevBaseline.nodes)
                    updatedNodes[targetNodeId] = prevSig.copy(selectIndex = index)
                    nextBaseline = PersistedConversationBaseline(
                        generation = prevBaseline.generation,
                        revision = prevBaseline.revision,
                        replyEpoch = prevBaseline.replyEpoch,
                        ftsEpoch = prevBaseline.ftsEpoch,
                        nodes = updatedNodes,
                        ftsByNode = prevBaseline.ftsByNode,
                    )
                }
            }
            committed = true
        } finally {
            finishBaselineWrite(id, mySeq, committed, nextBaseline)
        }
    }

    /**
     * 单列更新会话的文件夹归属，folderId 为 null 表示移出文件夹（未归类）。
     */
    suspend fun updateConversationFolderId(conversationId: Uuid, folderId: Uuid?) {
        conversationDAO.updateFolderId(
            id = conversationId.toString(),
            folderId = folderId?.toString() ?: ""
        )
    }

    /** Recheck ownership in the same Room transaction as the move and optional first folder insert. */
    internal suspend fun moveDrawerConversation(
        current: Conversation,
        target: Conversation,
        resetWorkspace: Boolean,
        create: Folder?,
        canMove: suspend () -> Boolean,
    ): Long = database.withTransaction {
        val id = current.id.toString()
        val row = conversationDAO.getConversationById(id)
        if (row == null || !conversationEntityToConversation(row, emptyList()).matchesDrawerSelection(current)) {
            throw MutationConflictException("Conversation $id changed")
        }
        if (current.assistantId == target.assistantId) {
            val folderId = target.folderId
            if (folderId != null) {
                val folders = database.folderDao()
                val existing = folders.getFolderById(folderId.toString())
                if (create != null) {
                    if (existing != null || create.id != folderId || create.assistantId != current.assistantId) {
                        throw MutationConflictException("Folder $folderId changed")
                    }
                    folders.insert(create.toEntity())
                } else if (existing?.assistantId != row.assistantId) {
                    throw MutationConflictException("Folder $folderId is unavailable")
                }
            }
            if (!canMove()) throw MutationConflictException("Conversation $id changed")
            updateConversationFolderId(current.id, folderId)
        } else {
            // Unreadable CLI state and undelivered material must not silently change recipient.
            if ((row.cliSession.isNotEmpty() && current.cliSession == null) ||
                conversationDAO.hasCompanionInbox(id) || !canMove()
            ) {
                throw MutationConflictException("Conversation $id cannot change recipient")
            }
            updateConversationAssistantAndCli(
                conversationId = current.id,
                assistantId = target.assistantId,
                resetWorkspaceFields = resetWorkspace,
                workspaceCwd = target.workspaceCwd,
                workspaceCwdScoped = target.workspaceCwdScoped,
                cliSession = target.cliSession,
                updateCliSession = resetWorkspace || target.cliSession != current.cliSession,
            )
        }
        checkNotNull(conversationDAO.getConversationById(id)).revision
    }

    // Keep the previous plain config readable. A policy alone must not opt old boards into Trine.
    @kotlinx.serialization.Serializable
    private data class StoredCollaboration(val config: CollaborationConfig?, val subagents: SubagentPolicy)

    private fun encodeCollaboration(config: CollaborationConfig?, policy: SubagentPolicy): String? =
        if (policy == SubagentPolicy() && config?.mainAware != false) config?.let { JsonInstant.encodeToString(it) }
        else JsonInstant.encodeToString(StoredCollaboration(config, policy))

    private fun decodeCollaboration(raw: String?): StoredCollaboration {
        if (raw == null) return StoredCollaboration(null, SubagentPolicy())
        val value = JsonInstant.parseToJsonElement(raw) as JsonObject
        return if ("subagents" in value) JsonInstant.decodeFromJsonElement(StoredCollaboration.serializer(), value)
        else {
            val config = JsonInstant.decodeFromJsonElement(CollaborationConfig.serializer(), value)
            StoredCollaboration(config, SubagentPolicy(legacySoloOptOut =
                config.mode == me.rerere.rikkihub.data.model.CollaborationMode.SOLO && !config.mainAware))
        }
    }

    suspend fun updateCollaboration(current: Conversation, config: CollaborationConfig?): Long {
        val updated = conversationDAO.updateCollaboration(
            id = current.id.toString(),
            config = encodeCollaboration(config, current.subagents),
            expectedRevision = current.revision,
            expectedGeneration = current.generation,
        )
        if (updated != 1) throw MutationConflictException("Conversation ${current.id} changed or was deleted")
        return current.revision + 1
    }

    suspend fun updateCompression(conversationId: Uuid, compression: me.rerere.rikkihub.data.ai.ConversationCompressionOverride?) {
        conversationDAO.updateCompression(
            id = conversationId.toString(),
            compression = compression?.takeUnless { it.isEmpty }?.let { JsonInstant.encodeToString(it) }.orEmpty(),
        )
    }

    /** 单列更新会话级 system prompt 覆写，null 表示清除（列内以空串存储）。 */
    suspend fun updateCustomSystemPrompt(conversationId: Uuid, customSystemPrompt: String?) {
        conversationDAO.updateCustomSystemPrompt(
            id = conversationId.toString(),
            customSystemPrompt = customSystemPrompt ?: ""
        )
    }

    /**
     * 单列更新会话的工作区 cwd，null 表示清除（列内以空串存储）。
     */
    suspend fun updateWorkspaceCwd(conversationId: Uuid, workspaceCwd: String?) {
        conversationDAO.updateWorkspaceCwd(
            id = conversationId.toString(),
            workspaceCwd = workspaceCwd ?: ""
        )
    }

    suspend fun updateWorkspaceCwdScoped(conversationId: Uuid, scoped: Boolean) {
        conversationDAO.updateWorkspaceCwdScoped(id = conversationId.toString(), scoped = scoped)
    }

    /** 单列更新会话里的酒馆状态（作者注释、聊天变量……）；不碰消息节点。 */
    suspend fun updateTavernMetadata(conversationId: Uuid, metadata: kotlinx.serialization.json.JsonObject) {
        conversationDAO.updateTavernMetadata(id = conversationId.toString(), tavernMetadata = JsonInstant.encodeToString(metadata))
    }

    internal suspend fun recoverTavernMetadata(
        current: Conversation,
        edit: (JsonObject) -> JsonObject,
    ): Pair<JsonObject, Long> {
        val id = current.id.toString()
        val owner = current.assistantId.toString()
        var missedRevision: Long? = null
        while (true) {
            val row = conversationDAO.getConversationByIdIncludingDeleted(id)
            if (row == null || row.deletedAt != null || row.assistantId != owner ||
                row.generation != current.generation || row.revision == missedRevision
            ) throw MutationConflictException("The original conversation has changed")

            val stored = JsonInstant.parseToJsonElement(row.tavernMetadata) as? JsonObject
                ?: throw MutationConflictException("The original conversation metadata has changed")
            val updated = edit(stored)
            if (updated == stored) return stored to row.revision
            val changed = conversationDAO.recoverTavernMetadata(
                id, owner, current.generation, row.revision, JsonInstant.encodeToString(updated),
            )
            if (changed == 1) return updated to row.revision + 1
            // Another write won. Reapply only this draft's changes to the newer row.
            missedRevision = row.revision
        }
    }

    /** 单列更新会话的 CLI 状态；不碰消息节点。null = 关闭 CLI。 */
    suspend fun updateCliSession(conversationId: Uuid, cliSession: ConversationCliSession?) {
        conversationDAO.updateCliSession(
            id = conversationId.toString(),
            cliSession = cliSession?.let { JsonInstant.encodeToString(it) }.orEmpty(),
        )
    }

    internal suspend fun updateCliSessionIfCurrent(current: Conversation, cli: ConversationCliSession?): Long {
        if (current.newConversation && current.revision == 0L && currentVersion(current.id) == null) return current.revision
        val id = current.id.toString()
        return database.withTransaction {
            val owner = conversationDAO.getConversationById(id) ?: replyConflict()
            if (owner.replyEpoch != current.replyEpoch || owner.assistantId != current.assistantId.toString()) replyConflict()
            val stored = if (cli?.agyPendingTurn != null && cli.agyPendingTurn != current.cliSession?.agyPendingTurn) {
                val pending = JsonInstant.decodeFromString<AgyPendingTurn>(cli.agyPendingTurn)
                val turn = messageNodeDAO.turnsForReply(id, pending.reply.toString()).singleOrNull()
                if (turn != null) {
                    if (turn.questionId != pending.question.toString() || turn.replyEpoch != current.replyEpoch ||
                        turn.generation != current.generation || turn.attemptId != null && turn.attemptId != pending.attemptId ||
                        turn.replacementQuestionId != null && turn.replacementQuestionId != pending.questionId.toString()
                    ) replyConflict()
                    if (pending.isReroll) {
                        val row = messageNodeDAO.getNodeById(id, turn.questionNodeId) ?: replyConflict()
                        val node = decodeNodeOrSkip(row, emptySet()) { replyConflict() } ?: replyConflict()
                        if (node.currentMessage.id != pending.question) replyConflict()
                        if (node.messages.none { it.id == pending.questionId }) {
                            val question = pending.rerolled ?: current.getMessageNodeByMessageId(pending.questionId)
                                ?.messages?.singleOrNull { it.id == pending.questionId } ?: replyConflict()
                            val encoded = encodeNode(node.copy(messages = node.messages + question)).second
                            if (messageNodeDAO.updateActiveNode(id, row.id, row.nodeIndex, encoded, row.selectIndex) != 1) {
                                replyConflict()
                            }
                            markPendingIndex(id, current.generation, current.revision + 1)
                        }
                    }
                    val updated = turn.copy(attemptId = pending.attemptId,
                        replacementQuestionId = pending.questionId.toString().takeIf { pending.isReroll })
                    if (updated != turn && messageNodeDAO.updateTurn(updated) != 1) replyConflict()
                }
                if (turn == null || pending.rerolled == null) cli else cli.copy(
                    agyPendingTurn = JsonInstant.encodeToString(pending.copy(rerolledId = pending.questionId, rerolled = null)),
                )
            } else cli
            val updated = conversationDAO.updateCliSessionIfCurrent(
                id = id, cliSession = stored?.let { JsonInstant.encodeToString(it) }.orEmpty(),
                expectedRevision = current.revision, expectedGeneration = current.generation,
            )
            if (updated != 1) throw MutationConflictException("Conversation $id changed or was deleted")
            current.revision + 1
        }
    }

    private fun conversationSummaryToConversation(entity: LightConversationEntity): Conversation {
        return Conversation(
            id = Uuid.parse(entity.id),
            assistantId = Uuid.parse(entity.assistantId),
            title = entity.title,
            isPinned = entity.isPinned,
            createAt = Instant.ofEpochMilli(entity.createAt),
            updateAt = Instant.ofEpochMilli(entity.updateAt),
            messageNodes = emptyList(),
            folderId = entity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
            characterId = entity.characterId.ifEmpty { null }?.let { runCatching { Uuid.parse(it) }.getOrNull() },
            revision = entity.revision,
            generation = entity.generation,
        )
    }

    private suspend fun readConversation(
        conversationId: String,
        seedBaseline: Boolean = false,
        includeDeleted: Boolean = false,
    ): Conversation? {
        val outside = !database.inTransaction()
        val runtime = database.ftsRebuildRuntime
        val probe = if (seedBaseline && outside) {
            val epoch = runtime.baselineEpoch()
            synchronized(baselineLock) {
                BaselineReadProbe(
                    seq = mutationSeq,
                    hadInFlight = (inFlightWrites[conversationId] ?: 0) > 0,
                    cached = persistedBaselines[conversationId],
                    ftsEpoch = epoch,
                )
            }
        } else {
            BaselineReadProbe(0L, true, null, 0L)
        }
        var next: PersistedConversationBaseline? = null
        var policies = emptyList<String>()
        var canBackfillLegacyLong = false
        var cachedFtsForBackfill: Map<String, Map<String, PersistedFtsEntry>>? = null
        val result = database.withTransaction {
            val entity = (if (includeDeleted) conversationDAO.getConversationByIdIncludingDeleted(conversationId)
                else conversationDAO.getConversationById(conversationId)) ?: return@withTransaction null
            val baseline = probe.cached?.takeIf {
                it.generation == entity.generation && it.revision == entity.revision && it.replyEpoch == entity.replyEpoch
            }
            val reusableFts = baseline?.ftsByNode?.takeIf {
                baseline.ftsEpoch == probe.ftsEpoch &&
                    runtime.baselineEpoch() == probe.ftsEpoch &&
                    !runtime.isRunning()
            }
            cachedFtsForBackfill = reusableFts
            val raw = if (!probe.hadInFlight && (baseline == null || baseline.nodes.values.any { it.messages.get() == null })) {
                LinkedHashMap<String, PersistedNodeSig>()
            } else null
            val nodes = loadMessageNodes(conversationId, raw)
            if (raw != null && conversationId !in dirtyConversationIds) {
                next = PersistedConversationBaseline(
                    generation = entity.generation,
                    revision = entity.revision,
                    replyEpoch = entity.replyEpoch,
                    ftsEpoch = probe.ftsEpoch,
                    nodes = raw,
                    ftsByNode = reusableFts,
                )
            }
            canBackfillLegacyLong = seedBaseline && outside && !includeDeleted &&
                entity.deletedAt == null && !entity.hasReplyTails && conversationId !in dirtyConversationIds
            val chat = conversationEntityToConversation(entity, nodes)
            if (!entity.hasReplyTails) return@withTransaction chat
            val tails = messageNodeDAO.tails(conversationId)
            if (outside && !includeDeleted) {
                val active = nodes.mapTo(hashSetOf()) { it.id.toString() }
                policies = tails.filter { it.anchorNodeId in active && it.parkedCount == null && it.undoToken == null }
                    .mapNotNull { messageNodeDAO.readContext(conversationId, it.tailId, "policy", it.anchorNodeId) }
            }
            chat.copy(replyAnchorIds = tails.filter { it.undoToken == null }.mapTo(hashSetOf()) { Uuid.parse(it.anchorNodeId) })
        } ?: return null

        if (!database.inTransaction()) {
            val currentFtsEpoch = runtime.baselineEpoch()
            val rebuildRunning = runtime.isRunning()
            val ftsBaselineStillValid = !rebuildRunning && probe.ftsEpoch == currentFtsEpoch
            next?.let { candidate ->
                val safeCandidate = if (candidate.ftsByNode != null && !ftsBaselineStillValid) {
                    candidate.copy(ftsByNode = null, ftsEpoch = currentFtsEpoch)
                } else {
                    candidate
                }
                synchronized(baselineLock) {
                    if ((inFlightWrites[conversationId] ?: 0) == 0 && probe.seq >= lastGlobalClearSeq &&
                        persistedBaselines[conversationId] === probe.cached && (lastWriteSeq[conversationId] ?: 0L) <= probe.seq
                    ) persistedBaselines[conversationId] = safeCandidate
                }
            }
            if (canBackfillLegacyLong && !rebuildRunning) {
                val verifiedFts = if (ftsBaselineStillValid) cachedFtsForBackfill else null
                var candidateNodes: MutableList<MessageNode>? = null
                var candidateLongMessages: HashMap<String, Set<String>>? = null
                for (node in result.messageNodes) {
                    val nodeId = node.id.toString()
                    val baselineNodeFts = verifiedFts?.get(nodeId)
                    var longIds: HashSet<String>? = null
                    for (message in node.messages) {
                        if (!message.exceedsLegacyFtsLimit()) continue
                        val messageId = message.id.toString()
                        val alreadyTagged = baselineNodeFts?.get(messageId)?.chunks?.values?.any { it.hasChunkTag } == true
                        if (alreadyTagged) continue
                        if (longIds == null) longIds = HashSet()
                        longIds.add(messageId)
                    }
                    if (longIds != null) {
                        val nodesList = candidateNodes ?: mutableListOf<MessageNode>().also { candidateNodes = it }
                        val messagesMap = candidateLongMessages ?: HashMap<String, Set<String>>().also { candidateLongMessages = it }
                        nodesList.add(node)
                        messagesMap[nodeId] = longIds
                    }
                }
                if (candidateNodes != null && candidateLongMessages != null) {
                    backfillLegacyLongMessageIndex(result, candidateNodes, candidateLongMessages)
                }
            }
            for (policy in policies) ContextJournal.restoreReplyPolicy(result, policy)
        }
        return result
    }

    /**
     * 冷读顺带补齐：仅当本次已完整加载的长消息在旧索引中停留在 10,000 UTF-16 截断边界、
     * 且避开脏页、保留尾段、待补写与版本变更时，按节点补写分段索引。
     */
    private suspend fun backfillLegacyLongMessageIndex(
        chat: Conversation,
        candidateNodes: List<MessageNode>,
        candidateLongMessages: Map<String, Set<String>>,
    ) {
        val conversationId = chat.id.toString()
        val runtime = database.ftsRebuildRuntime
        try {
            val preTxFtsEpoch = runtime.baselineEpoch()
            val targetNodeIds = withContext(Dispatchers.IO) {
                messageFtsManager.findLegacyBoundaryNodeIds(conversationId, candidateLongMessages)
            }
            if (targetNodeIds.isEmpty()) return

            val nodesToUpdate = candidateNodes.filter { it.id.toString() in targetNodeIds }
            if (nodesToUpdate.isEmpty()) return

            val (prevCached, mySeq) = beginBaselineWrite(conversationId)
            var committed = false
            var nextBaseline: PersistedConversationBaseline? = null
            try {
                database.withTransaction {
                    if (runtime.isRunning() ||
                        runtime.baselineEpoch() != preTxFtsEpoch ||
                        conversationId in dirtyConversationIds
                    ) return@withTransaction
                    val current = conversationDAO.getConversationById(conversationId) ?: return@withTransaction
                    if (current.deletedAt != null ||
                        current.generation != chat.generation ||
                        current.revision != chat.revision ||
                        current.replyEpoch != chat.replyEpoch ||
                        current.hasReplyTails
                    ) return@withTransaction
                    val pending = database.operationReceiptDao().get("agy-search:$conversationId")
                    if (pending != null && pending.domain == "AGY_SEARCH" && pending.phase == "PENDING") {
                        return@withTransaction
                    }
                    val txFtsEpoch = runtime.baselineEpoch()
                    val reusableFts = prevCached?.takeIf {
                        it.generation == chat.generation &&
                            it.revision == chat.revision &&
                            it.replyEpoch == chat.replyEpoch &&
                            it.ftsEpoch == txFtsEpoch
                    }?.ftsByNode
                    if (reusableFts != null &&
                        nodesToUpdate.all { node ->
                            val nodeId = node.id.toString()
                            val nodeFts = reusableFts[nodeId]
                            candidateLongMessages[nodeId].orEmpty().all { msgId ->
                                nodeFts?.get(msgId)?.chunks?.values?.any { it.hasChunkTag } == true
                            }
                        }
                    ) {
                        nextBaseline = prevCached
                        committed = true
                        return@withTransaction
                    }
                    val nextFts = messageFtsManager.indexConversationDeltaSync(
                        conversationId = conversationId,
                        changedNodes = nodesToUpdate,
                        removedNodeIds = emptyList(),
                        currentFtsByNode = reusableFts,
                        validNodeIds = null,
                    )
                    if (prevCached != null &&
                        prevCached.generation == chat.generation &&
                        prevCached.revision == chat.revision &&
                        prevCached.replyEpoch == chat.replyEpoch
                    ) {
                        nextBaseline = prevCached.copy(
                            ftsByNode = if (runtime.isRunning()) null else nextFts,
                            ftsEpoch = txFtsEpoch,
                        )
                        committed = true
                    }
                }
            } finally {
                finishBaselineWrite(conversationId, mySeq, committed, nextBaseline)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            Log.w(TAG, "backfillLegacyLongMessageIndex skipped for $conversationId", error)
        }
    }

    // The caller owns the transaction covering the parent, favourites and every page and chunk.
    private suspend fun loadMessageNodes(
        conversationId: String,
        rawBaselineNodes: MutableMap<String, PersistedNodeSig>? = null,
    ): List<MessageNode> {
        val favoriteNodeIds = favoriteDAO.getFavoriteNodeIdsOfConversation(conversationId)
            .mapNotNullTo(hashSetOf(), Uuid::parseOrNull)
        var skippedAnyRow = false
        val loaded = mutableListOf<MessageNode>()
        var offset = 0
        val pageSize = 64

        fun acceptEntity(entity: MessageNodeEntity) {
            val decoded = decodeNodeOrSkip(
                entity = entity,
                favoriteNodeIds = favoriteNodeIds,
                onSkip = { e ->
                    skippedAnyRow = true
                    Log.w(TAG, "loadMessageNodes: skip corrupt node ${entity.id} in $conversationId", e)
                },
            ) ?: return
            rawBaselineNodes?.put(
                entity.id,
                PersistedNodeSig(
                    nodeIndex = entity.nodeIndex,
                    selectIndex = entity.selectIndex,
                    messages = decoded.messages,
                ),
            )
            loaded.add(decoded)
        }

        while (true) {
            val page = readNodePageOrSkip(
                read = { messageNodeDAO.getNodesOfConversationPaged(conversationId, pageSize, offset) },
                onSkip = { e ->
                    val kind = if (e is SQLiteBlobTooBigException) "oversized" else "broken"
                    Log.w(
                        TAG,
                        "loadMessageNodes: $kind 64-row window at offset=$offset for $conversationId, retrying row-by-row",
                        e,
                    )
                },
            )
            if (page != null) {
                if (page.isEmpty()) break
                page.forEach(::acceptEntity)
                offset += page.size
                if (page.size < pageSize) break
                continue
            }

            val pageIds = readNodePageOrSkip(
                read = { messageNodeDAO.getNodeIdsOfConversationPaged(conversationId, pageSize, offset) },
                onSkip = { e ->
                    skippedAnyRow = true
                    Log.w(TAG, "loadMessageNodes: failed reading node IDs at offset=$offset for $conversationId", e)
                },
            )
            if (pageIds == null) {
                offset += pageSize
                continue
            }
            if (pageIds.isEmpty()) break
            for (nodeId in pageIds) {
                var readFailed = false
                val entity = readSingleNodeOrSkip(
                    read = { messageNodeDAO.getNodeById(conversationId, nodeId) },
                    onSkip = { e ->
                        readFailed = true
                        skippedAnyRow = true
                        val kind = if (e is SQLiteBlobTooBigException) "oversized" else "broken"
                        Log.w(TAG, "loadMessageNodes: skip $kind node $nodeId in $conversationId", e)
                    },
                )
                if (!readFailed && entity != null) acceptEntity(entity) else skippedAnyRow = true
            }
            offset += pageIds.size
            if (pageIds.size < pageSize) break
        }

        if (skippedAnyRow) {
            dirtyConversationIds.add(conversationId)
            dirtyNodeSignatures[conversationId] = loaded.associate {
                it.id.toString() to nodeSignature(it)
            }
        } else {
            dirtyConversationIds.remove(conversationId)
            dirtyNodeSignatures.remove(conversationId)
        }
        if (skippedAnyRow) synchronized(baselineLock) { persistedBaselines.remove(conversationId) }
        return loaded
    }

    private fun encodeNode(node: MessageNode) = CodemodeRunLogStore.enforceNodeUtf8Budget(
        filesManager.filesDir(), node.messages, extensions = node.storedExtensions,
    )

    private suspend fun saveMessageNodes(
        conversationId: String,
        nodes: List<MessageNode>,
    ): Map<String, PersistedNodeSig> {
        if (nodes.isEmpty()) return emptyMap()
        val signatures = LinkedHashMap<String, PersistedNodeSig>(nodes.size * 2)
        val batch = NodeBatch(messageNodeDAO::insertAll)
        nodes.forEachIndexed { index, node ->
            val id = node.id.toString()
            val (stored, json) = encodeNode(node)
            batch.add(MessageNodeEntity(id, conversationId, index, json, node.selectIndex))
            signatures[id] = PersistedNodeSig(index, node.selectIndex, node.messages, stored)
        }
        batch.flush()
        return signatures
    }
}

/**
 * 轻量级的会话查询结果，不包含 nodes 和 suggestions 字段
 */
data class LightConversationEntity(
    val id: String,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val createAt: Long,
    val updateAt: Long,
    val folderId: String = "",
    val characterId: String = "",
    val revision: Long = 0,
    val generation: Long = 0,
)

internal fun Conversation.matchesDrawerSelection(selected: Conversation): Boolean =
    id == selected.id && deletedAt == null && generation == selected.generation && revision == selected.revision &&
        assistantId == selected.assistantId && folderId == selected.folderId && title == selected.title &&
        createAt.toEpochMilli() == selected.createAt.toEpochMilli()

data class ConversationPageResult(
    val items: List<Conversation>,
    val nextOffset: Int?,
)

/**
 * 存储清理引用检查的 needle 集合（纯函数，可单测）。
 * 覆盖持久化形态：
 * 1. `"file://<abs>"` —— part.url 的 JSON 字符串精确形态（含引号）；
 * 2. `file://<abs>` —— 裸 URL，命中 Tool.input/ServerTool 等 JSON 串内 `\"file://…\"` 转义嵌套；
 * 3. `upload/<name>` 与 `upload\/<name>` / `upload\\/<name>` —— 裸相对路径及 JSON 转义斜杠形态；
 * 4. 对含非 `[A-Za-z0-9._-]+` 字符的历史文件名，补充 Android `Uri.encode` 与 RFC 3986 百分号编码变体。
 */
internal fun storageFileReferenceNeedles(fileUrl: String, relativePath: String): List<String> {
    val trimmedUrl = fileUrl.trim()
    val trimmedRel = relativePath.trim()
    return buildList {
        if (trimmedUrl.isNotEmpty()) {
            add(JsonInstant.encodeToString(trimmedUrl)) // 形如 "file:///…"（带引号）
            add(trimmedUrl)
        }
        if (trimmedRel.isNotEmpty()) {
            add(trimmedRel)
            if (trimmedRel.startsWith("upload/")) {
                val name = trimmedRel.removePrefix("upload/")
                if (name.isNotEmpty()) {
                    add("upload\\/$name")
                    add("upload\\\\/$name")
                    add("upload\\\\\\/$name")
                    addAll(buildUnusualUploadCandidateNeedles(trimmedRel))
                }
            }
        }
    }.map { it.trim() }
        .filter { it.length >= 6 }
        .distinct()
}

private const val UPLOAD_SCAN_PAGE_SIZE = 32
private const val HEX_UPPER = "0123456789ABCDEF"
private const val ANDROID_URI_SEGMENT_ALLOW = "_-!.~'()*"
private const val RFC3986_SEGMENT_ALLOW = "_-.~"
private val STANDARD_UPLOAD_NAME_REGEX = Regex("^[A-Za-z0-9._-]+$")

internal suspend fun hasReferencedUploadPathInActiveRows(
    relativePath: String,
    pageSize: Int = UPLOAD_SCAN_PAGE_SIZE,
    fetchPage: suspend (afterRowId: Long, limit: Int) -> List<ActiveMessageNodeRow>,
): Boolean {
    val trimmed = relativePath.trim()
    if (!trimmed.startsWith("upload/")) return false
    val unusualCandidates = buildUnusualCandidateNameVariantMap(listOf(trimmed))
    val found = HashSet<String>()
    var afterRowId = 0L
    while (true) {
        val page = try {
            fetchPage(afterRowId, pageSize)
        } catch (e: CancellationException) {
            throw e
        } catch (_: SQLiteBlobTooBigException) {
            null
        }

        if (page == null) {
            repeat(pageSize) {
                val single = fetchPage(afterRowId, 1)
                if (single.isEmpty()) return false
                val row = single[0]
                found.clear()
                extractReferencedUploadPathsInto(row.messages, unusualCandidates, found)
                if (trimmed in found) return true
                afterRowId = row.rowId
            }
            continue
        }

        if (page.isEmpty()) break
        for (row in page) {
            found.clear()
            extractReferencedUploadPathsInto(row.messages, unusualCandidates, found)
            if (trimmed in found) return true
            afterRowId = row.rowId
        }
        if (page.size < pageSize) break
    }
    return false
}

internal suspend fun scanActiveUploadMessageRows(
    candidateRelativePaths: Collection<String> = emptyList(),
    pageSize: Int = UPLOAD_SCAN_PAGE_SIZE,
    fetchPage: suspend (afterRowId: Long, limit: Int) -> List<ActiveMessageNodeRow>,
): Set<String> {
    val unusualCandidates = buildUnusualCandidateNameVariantMap(candidateRelativePaths)
    val referenced = HashSet<String>()
    var afterRowId = 0L
    while (true) {
        val page = try {
            fetchPage(afterRowId, pageSize)
        } catch (e: CancellationException) {
            throw e
        } catch (_: SQLiteBlobTooBigException) {
            null
        }

        if (page == null) {
            // 多行总和超出 CursorWindow 时降级 limit=1 读取健康行；
            // 若单行自身超限或抛任何异常，直接向外重抛触发批处理 CHECK_FAILED（绝不静默跳过）。
            repeat(pageSize) {
                val single = fetchPage(afterRowId, 1)
                if (single.isEmpty()) return referenced
                val row = single[0]
                extractReferencedUploadPathsInto(row.messages, unusualCandidates, referenced)
                afterRowId = row.rowId
            }
            continue
        }

        if (page.isEmpty()) break
        for (row in page) {
            extractReferencedUploadPathsInto(row.messages, unusualCandidates, referenced)
            afterRowId = row.rowId
        }
        if (page.size < pageSize) break
    }
    return referenced
}

internal fun extractReferencedUploadPathsFromMessages(
    messages: String,
    candidateRelativePaths: Collection<String> = emptyList(),
): Set<String> {
    val unusual = buildUnusualCandidateNameVariantMap(candidateRelativePaths)
    return HashSet<String>().also { out ->
        extractReferencedUploadPathsInto(messages, unusual, out)
    }
}

internal fun buildUnusualCandidateNameVariantMap(
    candidateRelativePaths: Collection<String>,
): Map<String, List<String>> {
    if (candidateRelativePaths.isEmpty()) return emptyMap()
    val map = LinkedHashMap<String, List<String>>()
    for (rawPath in candidateRelativePaths) {
        val trimmed = rawPath.trim()
        val variants = buildUnusualUploadNameVariants(trimmed)
        if (variants.isNotEmpty()) {
            map[trimmed] = variants
        }
    }
    return map
}

internal fun buildUnusualUploadNameVariants(relativePath: String): List<String> {
    val trimmed = relativePath.trim()
    if (!trimmed.startsWith("upload/")) return emptyList()
    val name = trimmed.removePrefix("upload/")
    if (name.isEmpty() || STANDARD_UPLOAD_NAME_REGEX.matches(name)) return emptyList()

    return buildSet {
        add(name)
        add(JsonInstant.encodeToString(name).removeSurrounding("\""))
        add(encodeUploadPercentUtf8(name, ANDROID_URI_SEGMENT_ALLOW))
        add(encodeUploadPercentUtf8(name, RFC3986_SEGMENT_ALLOW))
        add(encodeUploadPercentUtf8(name, "$ANDROID_URI_SEGMENT_ALLOW+"))
    }.filter { it.isNotEmpty() }
}

internal fun buildUnusualUploadCandidateNeedles(relativePath: String): List<String> {
    val rawVariants = buildUnusualUploadNameVariants(relativePath)
    if (rawVariants.isEmpty()) return emptyList()
    return buildList {
        for (variant in rawVariants) {
            add("upload/$variant")
            add("upload\\/$variant")
            add("upload\\\\/$variant")
            add("upload\\\\\\/$variant")
        }
    }.filter { it.length >= 6 }.distinct()
}

internal fun extractReferencedUploadPathsInto(
    messages: String,
    unusualCandidateVariants: Map<String, List<String>>,
    out: MutableSet<String>,
) {
    val len = messages.length
    var fromIndex = 0
    while (fromIndex < len) {
        val idx = messages.indexOf("upload", fromIndex)
        if (idx < 0) break
        var slashIdx = idx + 6
        while (slashIdx < len && messages[slashIdx] == '\\') {
            slashIdx++
        }
        if (slashIdx >= len || messages[slashIdx] != '/') {
            fromIndex = idx + 6
            continue
        }
        val nameStart = slashIdx + 1
        var end = nameStart
        while (end < len && !isUploadTokenDelimiter(messages[end])) {
            end++
        }
        if (end > nameStart) {
            val rawName = messages.substring(nameStart, end)
            out.add("upload/$rawName")
            val decoded = decodeUploadPercentUtf8(rawName)
            if (decoded.isNotEmpty()) {
                out.add("upload/$decoded")
            }
        }
        if (unusualCandidateVariants.isNotEmpty()) {
            for ((candidateRelPath, variants) in unusualCandidateVariants) {
                if (candidateRelPath in out) continue
                if (variants.any { messages.startsWith(it, nameStart) }) {
                    out.add(candidateRelPath)
                }
            }
        }
        fromIndex = nameStart
    }
}

private fun isUploadTokenDelimiter(ch: Char): Boolean = when (ch) {
    '"', '\'', '\\', '/', '<', '>', ')', ']', '}', '?', '#' -> true
    else -> ch.isWhitespace() || ch.code < 0x20
}

/**
 * 纯 Kotlin RFC 3986 UTF-8 百分号解码（保留字面量 `+` 原样，与 `android.net.Uri.decode` 一致，
 * 绝不使用会把 `+` 篡改为空格的 `URLDecoder`；不依赖 Android framework 以保证 JVM 单测安全）。
 */
internal fun decodeUploadPercentUtf8(input: String): String {
    if ('%' !in input) return input
    val len = input.length
    val out = StringBuilder(len)
    var byteBuf: ByteArray? = null
    var i = 0
    while (i < len) {
        if (input[i] == '%' && i + 2 < len) {
            val hi = hexDigitValue(input[i + 1])
            val lo = hexDigitValue(input[i + 2])
            if (hi >= 0 && lo >= 0) {
                val buf = byteBuf ?: ByteArray((len - i) / 3).also { byteBuf = it }
                var byteCount = 0
                while (i + 2 < len && input[i] == '%') {
                    val h = hexDigitValue(input[i + 1])
                    val l = hexDigitValue(input[i + 2])
                    if (h < 0 || l < 0) break
                    buf[byteCount++] = ((h shl 4) or l).toByte()
                    i += 3
                }
                out.append(String(buf, 0, byteCount, Charsets.UTF_8))
                continue
            }
        }
        out.append(input[i])
        i++
    }
    return out.toString()
}

internal fun encodeUploadPercentUtf8(
    input: String,
    allowChars: String = ANDROID_URI_SEGMENT_ALLOW,
): String {
    val sb = StringBuilder(input.length + 16)
    var i = 0
    while (i < input.length) {
        val ch = input[i]
        if ((ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') || allowChars.indexOf(ch) >= 0) {
            sb.append(ch)
            i++
        } else {
            val start = i
            i++
            while (i < input.length) {
                val c = input[i]
                if ((c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || allowChars.indexOf(c) >= 0) break
                i++
            }
            val bytes = input.substring(start, i).toByteArray(Charsets.UTF_8)
            for (b in bytes) {
                val unsigned = b.toInt() and 0xFF
                sb.append('%')
                sb.append(HEX_UPPER[unsigned ushr 4])
                sb.append(HEX_UPPER[unsigned and 0x0F])
            }
        }
    }
    return sb.toString()
}

private fun hexDigitValue(ch: Char): Int = when (ch) {
    in '0'..'9' -> ch - '0'
    in 'a'..'f' -> ch - 'a' + 10
    in 'A'..'F' -> ch - 'A' + 10
    else -> -1
}

/**
 * Reads one page of message nodes; null means the page is unreadable (oversized or broken row) and
 * is skipped. CancellationException is an IllegalStateException, so it has to be rethrown first:
 * swallowed, a cancelled load keeps "skipping" pages forever inside the Room transaction.
 */
internal suspend fun <T> readNodePageOrSkip(
    read: suspend () -> List<T>,
    onSkip: (Throwable) -> Unit,
): List<T>? = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (e: SQLiteBlobTooBigException) {
    onSkip(e)
    null
} catch (e: IllegalStateException) {
    onSkip(e)
    null
}

internal suspend fun <T> readSingleNodeOrSkip(
    read: suspend () -> T?,
    onSkip: (Throwable) -> Unit,
): T? = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (e: SQLiteBlobTooBigException) {
    onSkip(e)
    null
} catch (e: IllegalStateException) {
    onSkip(e)
    null
}

internal fun decodeNodeOrSkip(
    entity: MessageNodeEntity,
    favoriteNodeIds: Set<Uuid>,
    onSkip: (Throwable) -> Unit,
): MessageNode? = try {
    var extensions: Map<Uuid, JsonObject> = emptyMap()
    val messages = decodeStoredMessages(entity.messages) { extensions = it }
    val nodeId = Uuid.parse(entity.id)
    MessageNode(
        id = nodeId,
        messages = messages,
        selectIndex = entity.selectIndex.coerceIn(0, (messages.size - 1).coerceAtLeast(0)),
        isFavorite = favoriteNodeIds.contains(nodeId),
        storedExtensions = extensions,
    )
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    onSkip(e)
    null
}

private val SUBAGENT_RUN_LOG_REGEX = Regex("""/subagent_runs/([A-Za-z0-9_-]+\.json)""")
private val SUBAGENT_LOG_NAME_GUARD = Regex("""^[A-Za-z0-9_-]+\.json$""")

internal fun extractSubagentLogNamesFromMessages(messages: String): Set<String> {
    if (!messages.contains("/subagent_runs/")) return emptySet()
    val result = LinkedHashSet<String>()
    for (match in SUBAGENT_RUN_LOG_REGEX.findAll(messages)) {
        result.add(match.groupValues[1])
    }
    return result
}

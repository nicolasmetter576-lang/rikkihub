package me.rerere.rikkihub.desktop.storage

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.decodeStoredMessages
import me.rerere.ai.ui.encodeStoredMessages
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.NotFoundException
import java.security.MessageDigest
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.uuid.Uuid

data class DesktopMessageNode(
    val id: Uuid = Uuid.random(),
    val messages: List<UIMessage>,
    val selectIndex: Int = 0,
    val storedExtensions: Map<Uuid, JsonObject> = emptyMap(),
) {
    val currentMessage: UIMessage
        get() {
            check(messages.isNotEmpty() && selectIndex in messages.indices) {
                "MessageNode $id has invalid selectIndex=$selectIndex for size=${messages.size}"
            }
            return messages[selectIndex]
        }

    val role: MessageRole
        get() = messages.firstOrNull()?.role ?: MessageRole.USER
}

data class DesktopConversation(
    val id: Uuid,
    val assistantId: Uuid,
    val title: String = "",
    val messageNodes: List<DesktopMessageNode> = emptyList(),
    val isPinned: Boolean = false,
    val customSystemPrompt: String = "",
    val folderId: Uuid? = null,
    val createAt: Long,
    val updateAt: Long,
    val revision: Long = 0,
    val generation: Long = 0,
    val deletedAt: Long? = null,
    val replyEpoch: Long = 0,
    val headChangeId: String? = null,
    val syncScope: String = "normal",
    val extraJson: String = "{}",
) {
    val currentMessages: List<UIMessage>
        get() = messageNodes.map { it.currentMessage }

    val selectedBranch: String
        get() = computeSelectedBranch(messageNodes)

    val replyPathKey: String
        get() = selectedBranch

    val pathStamp: String
        get() = computePathStamp(messageNodes)

    fun getMessageNodeByMessageId(messageId: Uuid): DesktopMessageNode? =
        messageNodes.firstOrNull { node -> node.messages.any { it.id == messageId } }

    companion object {
        fun computeSelectedBranch(nodes: List<DesktopMessageNode>): String = buildString {
            for (node in nodes) {
                if (node.selectIndex > 0 && node.selectIndex in node.messages.indices) {
                    append(node.id).append('/').append(node.messages[node.selectIndex].id).append(';')
                }
            }
        }

        fun computePathStamp(nodes: List<DesktopMessageNode>): String {
            val raw = nodes.joinToString(";") { node ->
                val selectedId = if (node.selectIndex in node.messages.indices) {
                    node.messages[node.selectIndex].id.toString()
                } else {
                    ""
                }
                "${node.id}/$selectedId"
            }
            return MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }
}

data class DesktopConversationSummary(
    val id: Uuid,
    val assistantId: Uuid,
    val title: String,
    val isPinned: Boolean,
    val folderId: Uuid?,
    val createAt: Long,
    val updateAt: Long,
    val revision: Long,
    val generation: Long,
)

data class DesktopPagedResult<T>(
    val items: List<T>,
    val nextOffset: Int?,
    val hasMore: Boolean,
)

data class DesktopFolder(
    val id: Uuid,
    val assistantId: Uuid,
    val name: String,
    val sortIndex: Int,
    val createAt: Long,
)

data class DesktopSyncChange(
    val seq: Long,
    val changeId: String,
    val conversationId: String,
    val parentChangeId: String?,
    val originDeviceId: String,
    val changeKind: String,
    val selectedPathJson: String,
    val changedNodeIdsJson: String,
    val localRevision: Long,
    val localGeneration: Long,
    val createdAt: Long,
)

data class DesktopEditMessageResult(
    val conversation: DesktopConversation,
    val node: DesktopMessageNode,
    val nodeIndex: Int,
    val editedMessage: UIMessage,
    val undoToken: String,
    val branch: String,
    val replyPathKey: String,
)

data class DesktopDeleteMessageResult(
    val conversation: DesktopConversation,
    val undoToken: String,
    val removedNodeIds: List<Uuid>,
    val updatedNode: DesktopMessageNode?,
    val updatedNodeIndex: Int?,
)

data class DesktopSoftDeleteResult(
    val conversationId: Uuid,
    val generation: Long,
)

data class DesktopNodeLocation(
    val conversationId: Uuid,
    val nodeId: Uuid,
    val nodeIndex: Int,
    val messageId: Uuid,
    val selectIndex: Int,
)

sealed interface DesktopStoreEvent {
    val assistantId: Uuid
    val timestamp: Long

    data class ConversationListInvalidated(
        override val assistantId: Uuid,
        override val timestamp: Long,
    ) : DesktopStoreEvent

    data class ConversationChanged(
        val conversationId: Uuid,
        override val assistantId: Uuid,
        val kind: String,
        override val timestamp: Long,
    ) : DesktopStoreEvent

    data class FoldersChanged(
        override val assistantId: Uuid,
        val folders: List<DesktopFolder>,
        override val timestamp: Long,
    ) : DesktopStoreEvent
}

/**
 * Pure JVM conversation, message node, folder, and sync-change version-chain store.
 *
 * Reuses `:ai`'s [encodeStoredMessages] / [decodeStoredMessages] so unknown extension fields,
 * historical tool records, and error residues round-trip losslessly. Every stable commit
 * atomically appends to `conversation_sync_changes` and advances `conversations.head_change_id`
 * in the same SQLite transaction.
 */
class DesktopConversationStore(
    private val database: DesktopDatabase,
    private val identityStore: DesktopIdentityStore,
    private val ftsIndex: DesktopFtsIndex,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val UNDO_TTL_MILLIS: Long = 30_000L

        const val CHANGE_CREATE = "create"
        const val CHANGE_MESSAGE_APPEND = "message_append"
        const val CHANGE_REPLY_COMPLETE = "reply_complete"
        const val CHANGE_EDIT = "edit"
        const val CHANGE_REGENERATE = "regenerate"
        const val CHANGE_SELECT_CANDIDATE = "select_candidate"
        const val CHANGE_DELETE_MESSAGE = "delete_message"
        const val CHANGE_RESTORE_MESSAGE = "restore_message"
        const val CHANGE_METADATA_UPDATE = "metadata_update"
        const val CHANGE_SOFT_DELETE = "soft_delete"
        const val CHANGE_RESTORE_CONVERSATION = "restore_conversation"
    }

    private sealed interface UndoEntry {
        val conversationId: Uuid
        val expiresAt: Long

        data class DeleteMessage(
            override val conversationId: Uuid,
            override val expiresAt: Long,
            val nodeId: Uuid,
            val nodeIndex: Int,
            val removedMessage: UIMessage,
            val removedVersionIndex: Int,
            val previousSelectIndex: Int,
            val removedWholeNode: Boolean,
            val messageExtension: JsonObject?,
        ) : UndoEntry

        data class EditMessage(
            override val conversationId: Uuid,
            override val expiresAt: Long,
            val nodeId: Uuid,
            val addedMessageId: Uuid,
            val previousSelectIndex: Int,
        ) : UndoEntry
    }

    private val undoEntries = ConcurrentHashMap<String, UndoEntry>()

    internal val fullLoadCount = AtomicInteger(0)

    private val _events = MutableSharedFlow<DesktopStoreEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<DesktopStoreEvent> = _events.asSharedFlow()

    // ---------- Read APIs ----------

    suspend fun listConversationsPaged(
        assistantId: Uuid,
        folderId: String? = null,
        query: String? = null,
        offset: Int = 0,
        limit: Int = 20,
    ): DesktopPagedResult<DesktopConversationSummary> {
        if (offset < 0) throw BadRequestException("offset must be >= 0")
        if (limit !in 1..100) throw BadRequestException("limit must be in 1..100")
        val trimmedQuery = query?.trim().orEmpty()
        val trimmedFolder = folderId?.trim()

        return database.read { conn ->
            val whereParts = mutableListOf("assistant_id = ?", "deleted_at IS NULL")
            val params = mutableListOf<Any>(assistantId.toString())

            when {
                // Title search ignores folder filter (matches ConversationRoutes.kt:242-256)
                trimmedQuery.isNotEmpty() -> {
                    whereParts.add("instr(lower(title), lower(?)) > 0")
                    params.add(trimmedQuery)
                }

                trimmedFolder == null -> Unit

                trimmedFolder.isEmpty() || trimmedFolder == "none" -> {
                    whereParts.add("folder_id = ''")
                }

                else -> {
                    val folderUuid = runCatching { Uuid.parse(trimmedFolder) }
                        .getOrElse { throw BadRequestException("Invalid folderId") }
                    whereParts.add("folder_id = ?")
                    params.add(folderUuid.toString())
                }
            }

            val sql = """
                SELECT id, assistant_id, title, is_pinned, folder_id, create_at, update_at, revision, generation
                FROM conversations
                WHERE ${whereParts.joinToString(" AND ")}
                ORDER BY is_pinned DESC, update_at DESC, id ASC
                LIMIT ? OFFSET ?
            """.trimIndent()

            val rows = mutableListOf<DesktopConversationSummary>()
            conn.prepareStatement(sql).use { ps ->
                var idx = 1
                for (p in params) {
                    ps.setString(idx++, p.toString())
                }
                ps.setInt(idx++, limit + 1)
                ps.setInt(idx, offset)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        rows.add(
                            DesktopConversationSummary(
                                id = Uuid.parse(rs.getString(1)),
                                assistantId = Uuid.parse(rs.getString(2)),
                                title = rs.getString(3),
                                isPinned = rs.getInt(4) != 0,
                                folderId = rs.getString(5).takeIf { it.isNotBlank() }?.let(Uuid::parse),
                                createAt = rs.getLong(6),
                                updateAt = rs.getLong(7),
                                revision = rs.getLong(8),
                                generation = rs.getLong(9),
                            ),
                        )
                    }
                }
            }
            val hasMore = rows.size > limit
            val pageItems = if (hasMore) rows.subList(0, limit) else rows
            DesktopPagedResult(
                items = pageItems,
                nextOffset = if (hasMore) offset + pageItems.size else null,
                hasMore = hasMore,
            )
        }
    }

    suspend fun listConversations(assistantId: Uuid): List<DesktopConversationSummary> = database.read { conn ->
        buildList {
            conn.prepareStatement(
                """
                SELECT id, assistant_id, title, is_pinned, folder_id, create_at, update_at, revision, generation
                FROM conversations
                WHERE assistant_id = ? AND deleted_at IS NULL
                ORDER BY is_pinned DESC, update_at DESC, id ASC
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, assistantId.toString())
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        add(
                            DesktopConversationSummary(
                                id = Uuid.parse(rs.getString(1)),
                                assistantId = Uuid.parse(rs.getString(2)),
                                title = rs.getString(3),
                                isPinned = rs.getInt(4) != 0,
                                folderId = rs.getString(5).takeIf { it.isNotBlank() }?.let(Uuid::parse),
                                createAt = rs.getLong(6),
                                updateAt = rs.getLong(7),
                                revision = rs.getLong(8),
                                generation = rs.getLong(9),
                            ),
                        )
                    }
                }
            }
        }
    }

    suspend fun getConversation(id: Uuid, includeDeleted: Boolean = false): DesktopConversation? =
        database.read { conn -> loadConversationInTx(conn, id, includeDeleted = includeDeleted) }

    suspend fun existsConversation(id: Uuid): Boolean = database.read { conn ->
        conn.prepareStatement("SELECT 1 FROM conversations WHERE id = ? AND deleted_at IS NULL").use { ps ->
            ps.setString(1, id.toString())
            ps.executeQuery().use { it.next() }
        }
    }

    suspend fun getConversationTitle(id: Uuid): String? = database.read { conn ->
        conn.prepareStatement("SELECT title FROM conversations WHERE id = ? AND deleted_at IS NULL").use { ps ->
            ps.setString(1, id.toString())
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    suspend fun locateNode(
        conversationId: Uuid,
        nodeId: Uuid,
        messageId: Uuid? = null,
    ): DesktopNodeLocation? = database.read { conn ->
        val conversation = loadConversationInTx(conn, conversationId, includeDeleted = false) ?: return@read null
        val nodeIndex = conversation.messageNodes.indexOfFirst { it.id == nodeId }
        if (nodeIndex < 0) return@read null
        val node = conversation.messageNodes[nodeIndex]
        val resolvedSelect = if (messageId != null) {
            node.messages.indexOfFirst { it.id == messageId }.takeIf { it >= 0 } ?: return@read null
        } else {
            node.selectIndex
        }
        DesktopNodeLocation(
            conversationId = conversationId,
            nodeId = node.id,
            nodeIndex = nodeIndex,
            messageId = node.messages[resolvedSelect].id,
            selectIndex = resolvedSelect,
        )
    }

    suspend fun listSyncChanges(conversationId: Uuid): List<DesktopSyncChange> = database.read { conn ->
        buildList {
            conn.prepareStatement(
                """
                SELECT seq, change_id, conversation_id, parent_change_id, origin_device_id,
                       change_kind, selected_path_json, changed_node_ids_json,
                       local_revision, local_generation, created_at
                FROM conversation_sync_changes
                WHERE conversation_id = ?
                ORDER BY seq ASC
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, conversationId.toString())
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        add(
                            DesktopSyncChange(
                                seq = rs.getLong(1),
                                changeId = rs.getString(2),
                                conversationId = rs.getString(3),
                                parentChangeId = rs.getString(4),
                                originDeviceId = rs.getString(5),
                                changeKind = rs.getString(6),
                                selectedPathJson = rs.getString(7),
                                changedNodeIdsJson = rs.getString(8),
                                localRevision = rs.getLong(9),
                                localGeneration = rs.getLong(10),
                                createdAt = rs.getLong(11),
                            ),
                        )
                    }
                }
            }
        }
    }

    /**
     * Scans all active (non-deleted) conversation messages for managed upload paths
     * (`upload/<name>`) so attachment deletion never removes files referenced by history.
     */
    suspend fun referencedUploadRelativePaths(): Set<String> = database.read { conn ->
        val paths = linkedSetOf<String>()
        conn.prepareStatement(
            """
            SELECT mn.messages
            FROM message_node mn
            JOIN conversations c ON c.id = mn.conversation_id
            WHERE c.deleted_at IS NULL
            """.trimIndent(),
        ).use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    DesktopDraftStore.extractUploadPathsFromString(rs.getString(1), paths)
                }
            }
        }
        paths
    }

    suspend fun referencedUploadIds(): Set<Long> = database.read { conn ->
        val ids = linkedSetOf<Long>()
        conn.prepareStatement(
            """
            SELECT mn.messages
            FROM message_node mn
            JOIN conversations c ON c.id = mn.conversation_id
            WHERE c.deleted_at IS NULL
            """.trimIndent(),
        ).use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    DesktopDraftStore.extractUploadIdsFromString(rs.getString(1), ids)
                }
            }
        }
        ids
    }

    // ---------- Write APIs (Conversations & Messages) ----------

    suspend fun createConversation(
        id: Uuid = Uuid.random(),
        assistantId: Uuid,
        title: String = "",
        folderId: Uuid? = null,
        customSystemPrompt: String = "",
        initialNodes: List<DesktopMessageNode> = emptyList(),
    ): DesktopConversation {
        val now = nowMillis()
        val created = database.writeTransaction { conn ->
            if (folderId != null) {
                requireFolderBelongsToAssistantInTx(conn, folderId, assistantId)
            }
            val nextRevision = 1L
            conn.prepareStatement(
                """
                INSERT INTO conversations(
                    id, assistant_id, title, create_at, update_at, is_pinned,
                    custom_system_prompt, folder_id, revision, generation, deleted_at,
                    reply_epoch, head_change_id, sync_scope, extra_json
                ) VALUES (?, ?, ?, ?, ?, 0, ?, ?, ?, 0, NULL, 0, NULL, 'normal', '{}')
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, id.toString())
                ps.setString(2, assistantId.toString())
                ps.setString(3, title)
                ps.setLong(4, now)
                ps.setLong(5, now)
                ps.setString(6, customSystemPrompt)
                ps.setString(7, folderId?.toString().orEmpty())
                ps.setLong(8, nextRevision)
                ps.executeUpdate()
            }

            initialNodes.forEachIndexed { index, node ->
                upsertMessageNodeInTx(conn, id, index, node)
            }

            if (initialNodes.isNotEmpty()) {
                ftsIndex.replaceNodesInTx(
                    conn = conn,
                    conversationId = id.toString(),
                    changedNodes = initialNodes,
                    assumeAbsent = true,
                )
            }

            val changeId = appendSyncChangeInTx(
                conn = conn,
                conversationId = id,
                parentChangeId = null,
                changeKind = CHANGE_CREATE,
                nodes = initialNodes,
                changedNodeIds = initialNodes.map { it.id },
                localRevision = nextRevision,
                localGeneration = 0L,
                now = now,
            )

            DesktopConversation(
                id = id,
                assistantId = assistantId,
                title = title,
                messageNodes = initialNodes,
                isPinned = false,
                customSystemPrompt = customSystemPrompt,
                folderId = folderId,
                createAt = now,
                updateAt = now,
                revision = nextRevision,
                generation = 0L,
                deletedAt = null,
                replyEpoch = 0L,
                headChangeId = changeId,
            )
        }
        emitListAndChange(created.id, created.assistantId, CHANGE_CREATE, now)
        return created
    }

    /**
     * Appends a user message node to an existing conversation, or creates the conversation
     * atomically (honoring frontend pre-generated UUID + `folderId` + `initialTitle`) on first send.
     */
    suspend fun appendUserMessage(
        conversationId: Uuid,
        assistantId: Uuid,
        message: UIMessage,
        folderId: Uuid? = null,
        initialTitle: String? = null,
        nodeId: Uuid = Uuid.random(),
    ): DesktopConversation {
        val now = nowMillis()
        var changeKind = CHANGE_MESSAGE_APPEND
        val updated = database.writeTransaction { conn ->
            val existing = loadConversationInTx(conn, conversationId, includeDeleted = false)
            val newNode = DesktopMessageNode(id = nodeId, messages = listOf(message), selectIndex = 0)
            if (existing == null) {
                changeKind = CHANGE_CREATE
                if (folderId != null) {
                    requireFolderBelongsToAssistantInTx(conn, folderId, assistantId)
                }
                val title = initialTitle?.trim().orEmpty()
                val nextRevision = 1L
                conn.prepareStatement(
                    """
                    INSERT INTO conversations(
                        id, assistant_id, title, create_at, update_at, is_pinned,
                        custom_system_prompt, folder_id, revision, generation, deleted_at,
                        reply_epoch, head_change_id, sync_scope, extra_json
                    ) VALUES (?, ?, ?, ?, ?, 0, '', ?, ?, 0, NULL, 0, NULL, 'normal', '{}')
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, conversationId.toString())
                    ps.setString(2, assistantId.toString())
                    ps.setString(3, title)
                    ps.setLong(4, now)
                    ps.setLong(5, now)
                    ps.setString(6, folderId?.toString().orEmpty())
                    ps.setLong(7, nextRevision)
                    ps.executeUpdate()
                }
                val nodes = listOf(newNode)
                upsertMessageNodeInTx(conn, conversationId, 0, newNode)
                ftsIndex.replaceNodesInTx(
                    conn = conn,
                    conversationId = conversationId.toString(),
                    changedNodes = nodes,
                    assumeAbsent = true,
                )
                val changeId = appendSyncChangeInTx(
                    conn = conn,
                    conversationId = conversationId,
                    parentChangeId = null,
                    changeKind = CHANGE_CREATE,
                    nodes = nodes,
                    changedNodeIds = listOf(newNode.id),
                    localRevision = nextRevision,
                    localGeneration = 0L,
                    now = now,
                )
                DesktopConversation(
                    id = conversationId,
                    assistantId = assistantId,
                    title = title,
                    messageNodes = nodes,
                    isPinned = false,
                    customSystemPrompt = "",
                    folderId = folderId,
                    createAt = now,
                    updateAt = now,
                    revision = nextRevision,
                    generation = 0L,
                    deletedAt = null,
                    replyEpoch = 0L,
                    headChangeId = changeId,
                )
            } else {
                val nextIndex = existing.messageNodes.size
                val nextNodes = existing.messageNodes + newNode
                val nextRevision = existing.revision + 1
                upsertMessageNodeInTx(conn, conversationId, nextIndex, newNode)
                updateConversationHeaderInTx(
                    conn = conn,
                    id = conversationId,
                    updateAt = now,
                    revision = nextRevision,
                    replyEpoch = existing.replyEpoch,
                )
                ftsIndex.replaceNodesInTx(
                    conn = conn,
                    conversationId = conversationId.toString(),
                    changedNodes = listOf(newNode),
                )
                val changeId = appendSyncChangeInTx(
                    conn = conn,
                    conversationId = conversationId,
                    parentChangeId = existing.headChangeId,
                    changeKind = CHANGE_MESSAGE_APPEND,
                    nodes = nextNodes,
                    changedNodeIds = listOf(newNode.id),
                    localRevision = nextRevision,
                    localGeneration = existing.generation,
                    now = now,
                )
                existing.copy(
                    messageNodes = nextNodes,
                    updateAt = now,
                    revision = nextRevision,
                    headChangeId = changeId,
                )
            }
        }
        emitListAndChange(updated.id, updated.assistantId, changeKind, now)
        return updated
    }

    /**
     * Commits a stable (completed or cancelled-retained) assistant reply in a single transaction.
     * Must NEVER be called for intermediate streaming preview frames.
     */
    suspend fun commitAssistantReply(
        conversationId: Uuid,
        assistantMessage: UIMessage,
        targetNodeId: Uuid? = null,
        appendAsCandidate: Boolean = false,
        truncateAfterTargetNode: Boolean = false,
        changeKind: String = if (appendAsCandidate) CHANGE_REGENERATE else CHANGE_REPLY_COMPLETE,
    ): DesktopConversation {
        val now = nowMillis()
        val updated = database.writeTransaction { conn ->
            val existing = loadConversationInTx(conn, conversationId, includeDeleted = false)
                ?: throw NotFoundException("Conversation not found")

            val mutableNodes = existing.messageNodes.toMutableList()
            val changedIds = mutableListOf<Uuid>()
            val removedTailIds = mutableListOf<Uuid>()
            val ftsChangedNode: DesktopMessageNode
            var nextReplyEpoch = existing.replyEpoch

            val targetIndex = when {
                targetNodeId != null -> mutableNodes.indexOfFirst { it.id == targetNodeId }
                else -> mutableNodes.indexOfFirst { node -> node.messages.any { it.id == assistantMessage.id } }
            }

            if (targetIndex >= 0) {
                val target = mutableNodes[targetIndex]
                val sameMsgIdx = target.messages.indexOfFirst { it.id == assistantMessage.id }
                val nextMessages = target.messages.toMutableList()
                val nextSelectIndex = when {
                    sameMsgIdx >= 0 -> {
                        nextMessages[sameMsgIdx] = assistantMessage
                        sameMsgIdx
                    }

                    appendAsCandidate -> {
                        nextMessages.add(assistantMessage)
                        nextReplyEpoch++
                        nextMessages.lastIndex
                    }

                    else -> {
                        nextMessages.add(assistantMessage)
                        nextMessages.lastIndex
                    }
                }
                val updatedNode = target.copy(messages = nextMessages, selectIndex = nextSelectIndex)
                mutableNodes[targetIndex] = updatedNode
                changedIds.add(updatedNode.id)
                ftsChangedNode = updatedNode

                if (truncateAfterTargetNode && targetIndex + 1 < mutableNodes.size) {
                    val removedTail = mutableNodes.subList(targetIndex + 1, mutableNodes.size).toList()
                    for (removed in removedTail) {
                        deleteMessageNodeInTx(conn, conversationId, removed.id)
                        changedIds.add(removed.id)
                        removedTailIds.add(removed.id)
                    }
                    mutableNodes.subList(targetIndex + 1, mutableNodes.size).clear()
                    if (removedTail.isNotEmpty() && nextReplyEpoch == existing.replyEpoch) {
                        nextReplyEpoch++
                    }
                }
                upsertMessageNodeInTx(conn, conversationId, targetIndex, updatedNode)
            } else {
                val newNode = DesktopMessageNode(
                    id = targetNodeId ?: Uuid.random(),
                    messages = listOf(assistantMessage),
                    selectIndex = 0,
                )
                val insertIndex = mutableNodes.size
                mutableNodes.add(newNode)
                changedIds.add(newNode.id)
                ftsChangedNode = newNode
                upsertMessageNodeInTx(conn, conversationId, insertIndex, newNode)
            }

            val nextRevision = existing.revision + 1
            updateConversationHeaderInTx(
                conn = conn,
                id = conversationId,
                updateAt = now,
                revision = nextRevision,
                replyEpoch = nextReplyEpoch,
            )
            ftsIndex.replaceNodesInTx(
                conn = conn,
                conversationId = conversationId.toString(),
                changedNodes = listOf(ftsChangedNode),
                removedNodeIds = removedTailIds,
            )
            val changeId = appendSyncChangeInTx(
                conn = conn,
                conversationId = conversationId,
                parentChangeId = existing.headChangeId,
                changeKind = changeKind,
                nodes = mutableNodes,
                changedNodeIds = changedIds,
                localRevision = nextRevision,
                localGeneration = existing.generation,
                now = now,
            )
            existing.copy(
                messageNodes = mutableNodes,
                updateAt = now,
                revision = nextRevision,
                replyEpoch = nextReplyEpoch,
                headChangeId = changeId,
            )
        }
        emitListAndChange(updated.id, updated.assistantId, changeKind, now)
        return updated
    }

    /**
     * Edits a message by appending a new candidate version to its node, selecting it,
     * advancing `reply_epoch`, recording a 30s undo token, and appending a sync change.
     */
    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        newParts: List<UIMessagePart>,
        newMessageId: Uuid = Uuid.random(),
        truncateFollowingNodes: Boolean = false,
    ): DesktopEditMessageResult {
        val now = nowMillis()
        lateinit var result: DesktopEditMessageResult
        lateinit var pendingUndo: UndoEntry.EditMessage
        database.writeTransaction { conn ->
            val existing = loadConversationInTx(conn, conversationId, includeDeleted = false)
                ?: throw NotFoundException("Conversation not found")
            val nodeIndex = existing.messageNodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }
            if (nodeIndex < 0) throw NotFoundException("Message not found")

            val node = existing.messageNodes[nodeIndex]
            val source = node.messages.first { it.id == messageId }
            val previousSelectIndex = node.selectIndex
            val edited = UIMessage(
                id = newMessageId,
                role = source.role,
                parts = newParts,
                createdAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
                modelId = source.modelId,
                modelSnapshot = source.modelSnapshot,
            )
            val nextMessages = node.messages + edited
            val updatedNode = node.copy(messages = nextMessages, selectIndex = nextMessages.lastIndex)

            val mutableNodes = existing.messageNodes.toMutableList()
            mutableNodes[nodeIndex] = updatedNode
            val changedIds = mutableListOf(updatedNode.id)
            val removedTailIds = mutableListOf<Uuid>()

            if (truncateFollowingNodes && nodeIndex + 1 < mutableNodes.size) {
                val removedTail = mutableNodes.subList(nodeIndex + 1, mutableNodes.size).toList()
                for (removed in removedTail) {
                    deleteMessageNodeInTx(conn, conversationId, removed.id)
                    changedIds.add(removed.id)
                    removedTailIds.add(removed.id)
                }
                mutableNodes.subList(nodeIndex + 1, mutableNodes.size).clear()
            }

            upsertMessageNodeInTx(conn, conversationId, nodeIndex, updatedNode)

            val nextRevision = existing.revision + 1
            val nextReplyEpoch = existing.replyEpoch + 1
            updateConversationHeaderInTx(
                conn = conn,
                id = conversationId,
                updateAt = now,
                revision = nextRevision,
                replyEpoch = nextReplyEpoch,
            )
            ftsIndex.replaceNodesInTx(
                conn = conn,
                conversationId = conversationId.toString(),
                changedNodes = listOf(updatedNode),
                removedNodeIds = removedTailIds,
            )
            val changeId = appendSyncChangeInTx(
                conn = conn,
                conversationId = conversationId,
                parentChangeId = existing.headChangeId,
                changeKind = CHANGE_EDIT,
                nodes = mutableNodes,
                changedNodeIds = changedIds,
                localRevision = nextRevision,
                localGeneration = existing.generation,
                now = now,
            )

            val nextConversation = existing.copy(
                messageNodes = mutableNodes,
                updateAt = now,
                revision = nextRevision,
                replyEpoch = nextReplyEpoch,
                headChangeId = changeId,
            )

            val undoToken = Uuid.random().toString()
            pendingUndo = UndoEntry.EditMessage(
                conversationId = conversationId,
                expiresAt = now + UNDO_TTL_MILLIS,
                nodeId = updatedNode.id,
                addedMessageId = edited.id,
                previousSelectIndex = previousSelectIndex,
            )

            result = DesktopEditMessageResult(
                conversation = nextConversation,
                node = updatedNode,
                nodeIndex = nodeIndex,
                editedMessage = edited,
                undoToken = undoToken,
                branch = nextConversation.selectedBranch,
                replyPathKey = nextConversation.replyPathKey,
            )
        }
        pruneExpiredUndos(now)
        undoEntries[result.undoToken] = pendingUndo
        emitListAndChange(result.conversation.id, result.conversation.assistantId, CHANGE_EDIT, now)
        return result
    }

    /**
     * Switches the selected candidate (`selectIndex`) on [nodeId], updates `reply_epoch` / `pathStamp` / `replyPathKey`,
     * and records a `select_candidate` sync change.
     */
    suspend fun selectCandidate(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int,
    ): DesktopConversation {
        val now = nowMillis()
        val updated = database.writeTransaction { conn ->
            val existing = loadConversationInTx(conn, conversationId, includeDeleted = false)
                ?: throw NotFoundException("Conversation not found")
            val nodeIndex = existing.messageNodes.indexOfFirst { it.id == nodeId }
            if (nodeIndex < 0) throw NotFoundException("Message node not found")
            val node = existing.messageNodes[nodeIndex]
            if (selectIndex !in node.messages.indices) {
                throw BadRequestException("selectIndex $selectIndex out of bounds for ${node.messages.size} candidates")
            }
            if (node.selectIndex == selectIndex) return@writeTransaction existing

            val nextNode = node.copy(selectIndex = selectIndex)
            val nextNodes = existing.messageNodes.toMutableList().apply { set(nodeIndex, nextNode) }
            val nextRevision = existing.revision + 1
            val nextReplyEpoch = existing.replyEpoch + 1

            conn.prepareStatement(
                "UPDATE message_node SET select_index = ? WHERE id = ? AND conversation_id = ?",
            ).use { ps ->
                ps.setInt(1, selectIndex)
                ps.setString(2, nodeId.toString())
                ps.setString(3, conversationId.toString())
                val updatedRows = ps.executeUpdate()
                if (updatedRows != 1) throw ConflictException("Message node does not belong to conversation")
            }
            updateConversationHeaderInTx(
                conn = conn,
                id = conversationId,
                updateAt = now,
                revision = nextRevision,
                replyEpoch = nextReplyEpoch,
            )
            val changeId = appendSyncChangeInTx(
                conn = conn,
                conversationId = conversationId,
                parentChangeId = existing.headChangeId,
                changeKind = CHANGE_SELECT_CANDIDATE,
                nodes = nextNodes,
                changedNodeIds = listOf(nodeId),
                localRevision = nextRevision,
                localGeneration = existing.generation,
                now = now,
            )
            existing.copy(
                messageNodes = nextNodes,
                updateAt = now,
                revision = nextRevision,
                replyEpoch = nextReplyEpoch,
                headChangeId = changeId,
            )
        }
        emitListAndChange(updated.id, updated.assistantId, CHANGE_SELECT_CANDIDATE, now)
        return updated
    }

    /**
     * Deletes a single candidate version (if node has multiple candidates) or the whole message node
     * (if node has a single message), storing a 30s undo snapshot for [restoreMessage].
     */
    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
    ): DesktopDeleteMessageResult {
        val now = nowMillis()
        lateinit var result: DesktopDeleteMessageResult
        lateinit var pendingUndo: UndoEntry.DeleteMessage
        database.writeTransaction { conn ->
            val existing = loadConversationInTx(conn, conversationId, includeDeleted = false)
                ?: throw NotFoundException("Conversation not found")
            val nodeIndex = existing.messageNodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }
            if (nodeIndex < 0) throw NotFoundException("Message not found")

            val node = existing.messageNodes[nodeIndex]
            val versionIndex = node.messages.indexOfFirst { it.id == messageId }
            val removedMessage = node.messages[versionIndex]
            val removedExtension = node.storedExtensions[messageId]
            val mutableNodes = existing.messageNodes.toMutableList()
            val removedNodeIds = mutableListOf<Uuid>()
            var updatedNode: DesktopMessageNode? = null
            var updatedNodeIndex: Int? = null
            val removedWholeNode: Boolean

            if (node.messages.size <= 1) {
                removedWholeNode = true
                mutableNodes.removeAt(nodeIndex)
                removedNodeIds.add(node.id)
                deleteMessageNodeInTx(conn, conversationId, node.id)
                reindexMessageNodesInTx(conn, conversationId, mutableNodes)
            } else {
                removedWholeNode = false
                val remaining = node.messages.filterIndexed { i, _ -> i != versionIndex }
                val nextSelect = when {
                    node.selectIndex > versionIndex -> node.selectIndex - 1
                    else -> node.selectIndex.coerceIn(0, remaining.lastIndex)
                }
                val nextNode = node.copy(
                    messages = remaining,
                    selectIndex = nextSelect,
                    storedExtensions = node.storedExtensions - messageId,
                )
                mutableNodes[nodeIndex] = nextNode
                updatedNode = nextNode
                updatedNodeIndex = nodeIndex
                upsertMessageNodeInTx(conn, conversationId, nodeIndex, nextNode)
            }

            val nextRevision = existing.revision + 1
            val nextReplyEpoch = existing.replyEpoch + 1
            updateConversationHeaderInTx(
                conn = conn,
                id = conversationId,
                updateAt = now,
                revision = nextRevision,
                replyEpoch = nextReplyEpoch,
            )
            if (removedWholeNode) {
                ftsIndex.replaceNodesInTx(
                    conn = conn,
                    conversationId = conversationId.toString(),
                    removedNodeIds = listOf(node.id),
                )
            } else {
                ftsIndex.replaceNodesInTx(
                    conn = conn,
                    conversationId = conversationId.toString(),
                    changedNodes = listOfNotNull(updatedNode),
                )
            }
            val changeId = appendSyncChangeInTx(
                conn = conn,
                conversationId = conversationId,
                parentChangeId = existing.headChangeId,
                changeKind = CHANGE_DELETE_MESSAGE,
                nodes = mutableNodes,
                changedNodeIds = listOf(node.id),
                localRevision = nextRevision,
                localGeneration = existing.generation,
                now = now,
            )

            val nextConversation = existing.copy(
                messageNodes = mutableNodes,
                updateAt = now,
                revision = nextRevision,
                replyEpoch = nextReplyEpoch,
                headChangeId = changeId,
            )

            val undoToken = Uuid.random().toString()
            pendingUndo = UndoEntry.DeleteMessage(
                conversationId = conversationId,
                expiresAt = now + UNDO_TTL_MILLIS,
                nodeId = node.id,
                nodeIndex = nodeIndex,
                removedMessage = removedMessage,
                removedVersionIndex = versionIndex,
                previousSelectIndex = node.selectIndex,
                removedWholeNode = removedWholeNode,
                messageExtension = removedExtension,
            )

            result = DesktopDeleteMessageResult(
                conversation = nextConversation,
                undoToken = undoToken,
                removedNodeIds = removedNodeIds,
                updatedNode = updatedNode,
                updatedNodeIndex = updatedNodeIndex,
            )
        }
        pruneExpiredUndos(now)
        undoEntries[result.undoToken] = pendingUndo
        emitListAndChange(result.conversation.id, result.conversation.assistantId, CHANGE_DELETE_MESSAGE, now)
        return result
    }

    /**
     * Restores a deleted message / candidate version or reverts an edit within the 30s undo window.
     */
    suspend fun restoreMessage(
        conversationId: Uuid,
        undoToken: String,
    ): DesktopConversation {
        val now = nowMillis()
        pruneExpiredUndos(now)
        val entry = undoEntries.remove(undoToken)
            ?: throw NotFoundException("Undo token not found or expired")
        if (now > entry.expiresAt) {
            throw ConflictException("Undo token expired or conversation mismatch")
        }
        if (entry.conversationId != conversationId) {
            // Preserve the valid token for its owning conversation.
            undoEntries.putIfAbsent(undoToken, entry)
            throw ConflictException("Undo token expired or conversation mismatch")
        }

        val updated = try {
            database.writeTransaction { conn ->
                val existing = loadConversationInTx(conn, conversationId, includeDeleted = false)
                    ?: throw NotFoundException("Conversation not found")
                val mutableNodes = existing.messageNodes.toMutableList()
                val changedNodeId: Uuid
                val ftsChangedNode: DesktopMessageNode

                when (entry) {
                    is UndoEntry.DeleteMessage -> {
                        changedNodeId = entry.nodeId
                        val existingIdx = mutableNodes.indexOfFirst { it.id == entry.nodeId }
                        if (existingIdx >= 0) {
                            val current = mutableNodes[existingIdx]
                            val nextMsgs = current.messages.toMutableList()
                            if (nextMsgs.none { it.id == entry.removedMessage.id }) {
                                val insertAt = entry.removedVersionIndex.coerceIn(0, nextMsgs.size)
                                nextMsgs.add(insertAt, entry.removedMessage)
                            }
                            val nextExt = if (entry.messageExtension != null) {
                                current.storedExtensions + (entry.removedMessage.id to entry.messageExtension)
                            } else {
                                current.storedExtensions
                            }
                            val restoredNode = current.copy(
                                messages = nextMsgs,
                                selectIndex = entry.previousSelectIndex.coerceIn(0, nextMsgs.lastIndex),
                                storedExtensions = nextExt,
                            )
                            mutableNodes[existingIdx] = restoredNode
                            ftsChangedNode = restoredNode
                            upsertMessageNodeInTx(conn, conversationId, existingIdx, restoredNode)
                        } else {
                            val restoredExt = entry.messageExtension?.let { mapOf(entry.removedMessage.id to it) }.orEmpty()
                            val restoredNode = DesktopMessageNode(
                                id = entry.nodeId,
                                messages = listOf(entry.removedMessage),
                                selectIndex = 0,
                                storedExtensions = restoredExt,
                            )
                            val insertAt = entry.nodeIndex.coerceIn(0, mutableNodes.size)
                            mutableNodes.add(insertAt, restoredNode)
                            ftsChangedNode = restoredNode
                            upsertMessageNodeInTx(conn, conversationId, insertAt, restoredNode)
                            reindexMessageNodesInTx(conn, conversationId, mutableNodes)
                        }
                    }

                    is UndoEntry.EditMessage -> {
                        changedNodeId = entry.nodeId
                        val idx = mutableNodes.indexOfFirst { it.id == entry.nodeId }
                        if (idx < 0) throw ConflictException("Edited node no longer exists")
                        val current = mutableNodes[idx]
                        val remaining = current.messages.filterNot { it.id == entry.addedMessageId }
                        if (remaining.isEmpty()) throw ConflictException("Cannot revert only remaining version")
                        val reverted = current.copy(
                            messages = remaining,
                            selectIndex = entry.previousSelectIndex.coerceIn(0, remaining.lastIndex),
                        )
                        mutableNodes[idx] = reverted
                        ftsChangedNode = reverted
                        upsertMessageNodeInTx(conn, conversationId, idx, reverted)
                    }
                }

                val nextRevision = existing.revision + 1
                val nextReplyEpoch = existing.replyEpoch + 1
                updateConversationHeaderInTx(
                    conn = conn,
                    id = conversationId,
                    updateAt = now,
                    revision = nextRevision,
                    replyEpoch = nextReplyEpoch,
                )
                ftsIndex.replaceNodesInTx(
                    conn = conn,
                    conversationId = conversationId.toString(),
                    changedNodes = listOf(ftsChangedNode),
                )
                val changeId = appendSyncChangeInTx(
                    conn = conn,
                    conversationId = conversationId,
                    parentChangeId = existing.headChangeId,
                    changeKind = CHANGE_RESTORE_MESSAGE,
                    nodes = mutableNodes,
                    changedNodeIds = listOf(changedNodeId),
                    localRevision = nextRevision,
                    localGeneration = existing.generation,
                    now = now,
                )
                existing.copy(
                    messageNodes = mutableNodes,
                    updateAt = now,
                    revision = nextRevision,
                    replyEpoch = nextReplyEpoch,
                    headChangeId = changeId,
                )
            }
        } catch (t: Throwable) {
            // Release claimed token if the transaction rolled back and it is still unexpired.
            if (nowMillis() <= entry.expiresAt) {
                undoEntries.putIfAbsent(undoToken, entry)
            }
            throw t
        }
        emitListAndChange(updated.id, updated.assistantId, CHANGE_RESTORE_MESSAGE, now)
        return updated
    }

    // ---------- Soft delete & restore conversation ----------

    suspend fun softDeleteConversation(id: Uuid): DesktopSoftDeleteResult {
        val now = nowMillis()
        lateinit var assistantId: Uuid
        var nextGeneration = 0L
        database.writeTransaction { conn ->
            val existing = loadConversationInTx(conn, id, includeDeleted = false)
                ?: throw NotFoundException("Conversation not found")
            assistantId = existing.assistantId
            nextGeneration = existing.generation + 1
            val nextRevision = existing.revision + 1

            conn.prepareStatement(
                """
                UPDATE conversations
                SET deleted_at = ?, generation = ?, revision = ?, update_at = ?
                WHERE id = ?
                """.trimIndent(),
            ).use { ps ->
                ps.setLong(1, now)
                ps.setLong(2, nextGeneration)
                ps.setLong(3, nextRevision)
                ps.setLong(4, now)
                ps.setString(5, id.toString())
                ps.executeUpdate()
            }

            ftsIndex.deleteConversationInTx(conn, id.toString())
            appendSyncChangeInTx(
                conn = conn,
                conversationId = id,
                parentChangeId = existing.headChangeId,
                changeKind = CHANGE_SOFT_DELETE,
                nodes = existing.messageNodes,
                changedNodeIds = emptyList(),
                localRevision = nextRevision,
                localGeneration = nextGeneration,
                now = now,
            )
        }
        emitListAndChange(id, assistantId, CHANGE_SOFT_DELETE, now)
        return DesktopSoftDeleteResult(conversationId = id, generation = nextGeneration)
    }

    suspend fun restoreConversation(id: Uuid, expectedGeneration: Long): DesktopConversation {
        val now = nowMillis()
        val restored = database.writeTransaction { conn ->
            val existing = loadConversationInTx(conn, id, includeDeleted = true)
                ?: throw NotFoundException("Conversation not found")
            if (existing.deletedAt == null || existing.generation != expectedGeneration) {
                throw ConflictException("Conversation changed or no longer available")
            }
            val nextRevision = existing.revision + 1
            conn.prepareStatement(
                "UPDATE conversations SET deleted_at = NULL, revision = ?, update_at = ? WHERE id = ?",
            ).use { ps ->
                ps.setLong(1, nextRevision)
                ps.setLong(2, now)
                ps.setString(3, id.toString())
                ps.executeUpdate()
            }
            ftsIndex.indexConversationInTx(conn, id.toString(), existing.messageNodes)
            val changeId = appendSyncChangeInTx(
                conn = conn,
                conversationId = id,
                parentChangeId = existing.headChangeId,
                changeKind = CHANGE_RESTORE_CONVERSATION,
                nodes = existing.messageNodes,
                changedNodeIds = emptyList(),
                localRevision = nextRevision,
                localGeneration = existing.generation,
                now = now,
            )
            existing.copy(
                deletedAt = null,
                revision = nextRevision,
                updateAt = now,
                headChangeId = changeId,
            )
        }
        emitListAndChange(restored.id, restored.assistantId, CHANGE_RESTORE_CONVERSATION, now)
        return restored
    }

    suspend fun deleteConversationsOfAssistant(assistantId: Uuid) {
        val ids = listConversations(assistantId).map { it.id }
        for (id in ids) {
            runCatching { softDeleteConversation(id) }
        }
    }

    // ---------- Metadata updates ----------

    suspend fun updateTitle(id: Uuid, title: String): DesktopConversation =
        updateMetadata(id = id, title = title, updateTitle = true)

    suspend fun updateMetadata(
        id: Uuid,
        title: String? = null,
        updateTitle: Boolean = false,
        customSystemPrompt: String? = null,
        updateCustomSystemPrompt: Boolean = false,
    ): DesktopConversation {
        val now = nowMillis()
        val updated = database.writeTransaction { conn ->
            val existing = loadConversationInTx(conn, id, includeDeleted = false)
                ?: throw NotFoundException("Conversation not found")
            val nextTitle = if (updateTitle) title.orEmpty() else existing.title
            val nextPrompt = if (updateCustomSystemPrompt) customSystemPrompt.orEmpty() else existing.customSystemPrompt
            val nextRevision = existing.revision + 1

            conn.prepareStatement(
                """
                UPDATE conversations
                SET title = ?, custom_system_prompt = ?, revision = ?, update_at = ?
                WHERE id = ?
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, nextTitle)
                ps.setString(2, nextPrompt)
                ps.setLong(3, nextRevision)
                ps.setLong(4, now)
                ps.setString(5, id.toString())
                ps.executeUpdate()
            }
            val changeId = appendSyncChangeInTx(
                conn = conn,
                conversationId = id,
                parentChangeId = existing.headChangeId,
                changeKind = CHANGE_METADATA_UPDATE,
                nodes = existing.messageNodes,
                changedNodeIds = emptyList(),
                localRevision = nextRevision,
                localGeneration = existing.generation,
                now = now,
            )
            existing.copy(
                title = nextTitle,
                customSystemPrompt = nextPrompt,
                revision = nextRevision,
                updateAt = now,
                headChangeId = changeId,
            )
        }
        emitListAndChange(updated.id, updated.assistantId, CHANGE_METADATA_UPDATE, now)
        return updated
    }

    suspend fun togglePin(id: Uuid, pinned: Boolean? = null): DesktopConversation {
        val now = nowMillis()
        val updated = database.writeTransaction { conn ->
            val existing = loadConversationInTx(conn, id, includeDeleted = false)
                ?: throw NotFoundException("Conversation not found")
            val nextPinned = pinned ?: !existing.isPinned
            val nextRevision = existing.revision + 1
            conn.prepareStatement(
                "UPDATE conversations SET is_pinned = ?, revision = ?, update_at = ? WHERE id = ?",
            ).use { ps ->
                ps.setInt(1, if (nextPinned) 1 else 0)
                ps.setLong(2, nextRevision)
                ps.setLong(3, now)
                ps.setString(4, id.toString())
                ps.executeUpdate()
            }
            val changeId = appendSyncChangeInTx(
                conn = conn,
                conversationId = id,
                parentChangeId = existing.headChangeId,
                changeKind = CHANGE_METADATA_UPDATE,
                nodes = existing.messageNodes,
                changedNodeIds = emptyList(),
                localRevision = nextRevision,
                localGeneration = existing.generation,
                now = now,
            )
            existing.copy(
                isPinned = nextPinned,
                revision = nextRevision,
                updateAt = now,
                headChangeId = changeId,
            )
        }
        emitListAndChange(updated.id, updated.assistantId, CHANGE_METADATA_UPDATE, now)
        return updated
    }

    suspend fun moveToAssistant(id: Uuid, targetAssistantId: Uuid): DesktopConversation {
        val now = nowMillis()
        lateinit var previousAssistantId: Uuid
        val updated = database.writeTransaction { conn ->
            val existing = loadConversationInTx(conn, id, includeDeleted = false)
                ?: throw NotFoundException("Conversation not found")
            previousAssistantId = existing.assistantId
            val nextRevision = existing.revision + 1
            conn.prepareStatement(
                "UPDATE conversations SET assistant_id = ?, folder_id = '', revision = ?, update_at = ? WHERE id = ?",
            ).use { ps ->
                ps.setString(1, targetAssistantId.toString())
                ps.setLong(2, nextRevision)
                ps.setLong(3, now)
                ps.setString(4, id.toString())
                ps.executeUpdate()
            }
            val changeId = appendSyncChangeInTx(
                conn = conn,
                conversationId = id,
                parentChangeId = existing.headChangeId,
                changeKind = CHANGE_METADATA_UPDATE,
                nodes = existing.messageNodes,
                changedNodeIds = emptyList(),
                localRevision = nextRevision,
                localGeneration = existing.generation,
                now = now,
            )
            existing.copy(
                assistantId = targetAssistantId,
                folderId = null,
                revision = nextRevision,
                updateAt = now,
                headChangeId = changeId,
            )
        }
        if (previousAssistantId != targetAssistantId) {
            _events.tryEmit(DesktopStoreEvent.ConversationListInvalidated(previousAssistantId, now))
        }
        emitListAndChange(updated.id, updated.assistantId, CHANGE_METADATA_UPDATE, now)
        return updated
    }

    suspend fun moveToFolder(id: Uuid, folderId: Uuid?): DesktopConversation {
        val now = nowMillis()
        val updated = database.writeTransaction { conn ->
            val existing = loadConversationInTx(conn, id, includeDeleted = false)
                ?: throw NotFoundException("Conversation not found")
            if (folderId != null) {
                requireFolderBelongsToAssistantInTx(conn, folderId, existing.assistantId)
            }
            val nextRevision = existing.revision + 1
            conn.prepareStatement(
                "UPDATE conversations SET folder_id = ?, revision = ?, update_at = ? WHERE id = ?",
            ).use { ps ->
                ps.setString(1, folderId?.toString().orEmpty())
                ps.setLong(2, nextRevision)
                ps.setLong(3, now)
                ps.setString(4, id.toString())
                ps.executeUpdate()
            }
            val changeId = appendSyncChangeInTx(
                conn = conn,
                conversationId = id,
                parentChangeId = existing.headChangeId,
                changeKind = CHANGE_METADATA_UPDATE,
                nodes = existing.messageNodes,
                changedNodeIds = emptyList(),
                localRevision = nextRevision,
                localGeneration = existing.generation,
                now = now,
            )
            existing.copy(
                folderId = folderId,
                revision = nextRevision,
                updateAt = now,
                headChangeId = changeId,
            )
        }
        emitListAndChange(updated.id, updated.assistantId, CHANGE_METADATA_UPDATE, now)
        return updated
    }

    // ---------- Folder CRUD ----------

    suspend fun listFolders(assistantId: Uuid): List<DesktopFolder> = database.read { conn ->
        listFoldersInTx(conn, assistantId)
    }

    suspend fun createFolder(assistantId: Uuid, name: String): DesktopFolder {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) throw BadRequestException("Folder name must not be blank")
        val now = nowMillis()
        lateinit var folder: DesktopFolder
        val allFolders = database.writeTransaction { conn ->
            val nextSort = conn.prepareStatement(
                "SELECT COALESCE(MAX(sort_index), -1) + 1 FROM conversation_folder WHERE assistant_id = ?",
            ).use { ps ->
                ps.setString(1, assistantId.toString())
                ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
            folder = DesktopFolder(
                id = Uuid.random(),
                assistantId = assistantId,
                name = trimmed,
                sortIndex = nextSort,
                createAt = now,
            )
            conn.prepareStatement(
                """
                INSERT INTO conversation_folder(id, assistant_id, name, sort_index, create_at)
                VALUES (?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, folder.id.toString())
                ps.setString(2, assistantId.toString())
                ps.setString(3, trimmed)
                ps.setInt(4, nextSort)
                ps.setLong(5, now)
                ps.executeUpdate()
            }
            listFoldersInTx(conn, assistantId)
        }
        _events.tryEmit(DesktopStoreEvent.FoldersChanged(assistantId, allFolders, now))
        return folder
    }

    suspend fun renameFolder(folderId: Uuid, name: String): DesktopFolder {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) throw BadRequestException("Folder name must not be blank")
        val now = nowMillis()
        lateinit var renamed: DesktopFolder
        lateinit var allFolders: List<DesktopFolder>
        database.writeTransaction { conn ->
            val existing = loadFolderInTx(conn, folderId) ?: throw NotFoundException("Folder not found")
            conn.prepareStatement("UPDATE conversation_folder SET name = ? WHERE id = ?").use { ps ->
                ps.setString(1, trimmed)
                ps.setString(2, folderId.toString())
                ps.executeUpdate()
            }
            renamed = existing.copy(name = trimmed)
            allFolders = listFoldersInTx(conn, existing.assistantId)
        }
        _events.tryEmit(DesktopStoreEvent.FoldersChanged(renamed.assistantId, allFolders, now))
        return renamed
    }

    suspend fun deleteFolder(folderId: Uuid): Uuid {
        val now = nowMillis()
        lateinit var assistantId: Uuid
        lateinit var remainingFolders: List<DesktopFolder>
        database.writeTransaction { conn ->
            val existing = loadFolderInTx(conn, folderId) ?: throw NotFoundException("Folder not found")
            assistantId = existing.assistantId
            conn.prepareStatement("UPDATE conversations SET folder_id = '' WHERE folder_id = ?").use { ps ->
                ps.setString(1, folderId.toString())
                ps.executeUpdate()
            }
            conn.prepareStatement("DELETE FROM conversation_folder WHERE id = ?").use { ps ->
                ps.setString(1, folderId.toString())
                ps.executeUpdate()
            }
            remainingFolders = listFoldersInTx(conn, assistantId)
        }
        _events.tryEmit(DesktopStoreEvent.FoldersChanged(assistantId, remainingFolders, now))
        _events.tryEmit(DesktopStoreEvent.ConversationListInvalidated(assistantId, now))
        return assistantId
    }

    // ---------- Internal SQL helpers ----------

    private fun loadConversationInTx(
        conn: Connection,
        id: Uuid,
        includeDeleted: Boolean,
    ): DesktopConversation? {
        fullLoadCount.incrementAndGet()
        val deletedClause = if (includeDeleted) "" else "AND deleted_at IS NULL"
        val header = conn.prepareStatement(
            """
            SELECT assistant_id, title, create_at, update_at, is_pinned,
                   custom_system_prompt, folder_id, revision, generation,
                   deleted_at, reply_epoch, head_change_id, sync_scope, extra_json
            FROM conversations
            WHERE id = ? $deletedClause
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, id.toString())
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                val deletedAtObj = rs.getObject(10)
                val deletedAt = if (deletedAtObj == null) null else rs.getLong(10)
                DesktopConversation(
                    id = id,
                    assistantId = Uuid.parse(rs.getString(1)),
                    title = rs.getString(2),
                    createAt = rs.getLong(3),
                    updateAt = rs.getLong(4),
                    isPinned = rs.getInt(5) != 0,
                    customSystemPrompt = rs.getString(6),
                    folderId = rs.getString(7).takeIf { it.isNotBlank() }?.let(Uuid::parse),
                    revision = rs.getLong(8),
                    generation = rs.getLong(9),
                    deletedAt = deletedAt,
                    replyEpoch = rs.getLong(11),
                    headChangeId = rs.getString(12),
                    syncScope = rs.getString(13),
                    extraJson = rs.getString(14),
                )
            }
        }

        val nodes = buildList {
            conn.prepareStatement(
                "SELECT id, messages, select_index FROM message_node WHERE conversation_id = ? ORDER BY node_index ASC",
            ).use { ps ->
                ps.setString(1, id.toString())
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val nodeId = Uuid.parse(rs.getString(1))
                        val rawJson = rs.getString(2)
                        var extensions: Map<Uuid, JsonObject> = emptyMap()
                        val messages = decodeStoredMessages(rawJson) { extensions = it }
                        val selectIndex = rs.getInt(3).coerceIn(0, (messages.size - 1).coerceAtLeast(0))
                        add(
                            DesktopMessageNode(
                                id = nodeId,
                                messages = messages,
                                selectIndex = selectIndex,
                                storedExtensions = extensions,
                            ),
                        )
                    }
                }
            }
        }
        return header.copy(messageNodes = nodes)
    }

    private fun upsertMessageNodeInTx(
        conn: Connection,
        conversationId: Uuid,
        nodeIndex: Int,
        node: DesktopMessageNode,
    ) {
        val convIdStr = conversationId.toString()
        val existingRow = conn.prepareStatement("SELECT conversation_id, messages FROM message_node WHERE id = ?").use { ps ->
            ps.setString(1, node.id.toString())
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.getString(1) to rs.getString(2) else null
            }
        }
        if (existingRow != null && existingRow.first != convIdStr) {
            throw ConflictException("Message node ${node.id} belongs to another conversation")
        }
        val existingRaw = existingRow?.second
        val dbExtensions: Map<Uuid, JsonObject> = if (existingRaw != null) {
            var extracted: Map<Uuid, JsonObject> = emptyMap()
            runCatching { decodeStoredMessages(existingRaw) { extracted = it } }
            extracted
        } else {
            emptyMap()
        }
        val mergedExtensions = if (dbExtensions.isEmpty()) {
            node.storedExtensions
        } else {
            dbExtensions + node.storedExtensions
        }
        val encoded = encodeStoredMessages(
            messages = node.messages,
            extensions = mergedExtensions,
        )

        conn.prepareStatement(
            """
            INSERT INTO message_node(id, conversation_id, node_index, messages, select_index)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
                node_index = excluded.node_index,
                messages = excluded.messages,
                select_index = excluded.select_index
            WHERE message_node.conversation_id = excluded.conversation_id
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, node.id.toString())
            ps.setString(2, convIdStr)
            ps.setInt(3, nodeIndex)
            ps.setString(4, encoded)
            ps.setInt(5, node.selectIndex)
            val rows = ps.executeUpdate()
            if (rows != 1) {
                throw ConflictException("Message node ${node.id} write rejected due to conversation mismatch")
            }
        }
    }

    private fun deleteMessageNodeInTx(conn: Connection, conversationId: Uuid, nodeId: Uuid) {
        conn.prepareStatement("DELETE FROM message_node WHERE id = ? AND conversation_id = ?").use { ps ->
            ps.setString(1, nodeId.toString())
            ps.setString(2, conversationId.toString())
            ps.executeUpdate()
        }
    }

    private fun reindexMessageNodesInTx(conn: Connection, conversationId: Uuid, nodes: List<DesktopMessageNode>) {
        if (nodes.isEmpty()) return
        val convIdStr = conversationId.toString()
        conn.prepareStatement("UPDATE message_node SET node_index = ? WHERE id = ? AND conversation_id = ?").use { ps ->
            nodes.forEachIndexed { idx, node ->
                ps.setInt(1, idx)
                ps.setString(2, node.id.toString())
                ps.setString(3, convIdStr)
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun updateConversationHeaderInTx(
        conn: Connection,
        id: Uuid,
        updateAt: Long,
        revision: Long,
        replyEpoch: Long,
    ) {
        conn.prepareStatement(
            "UPDATE conversations SET update_at = ?, revision = ?, reply_epoch = ? WHERE id = ?",
        ).use { ps ->
            ps.setLong(1, updateAt)
            ps.setLong(2, revision)
            ps.setLong(3, replyEpoch)
            ps.setString(4, id.toString())
            ps.executeUpdate()
        }
    }

    private fun appendSyncChangeInTx(
        conn: Connection,
        conversationId: Uuid,
        parentChangeId: String?,
        changeKind: String,
        nodes: List<DesktopMessageNode>,
        changedNodeIds: List<Uuid>,
        localRevision: Long,
        localGeneration: Long,
        now: Long,
    ): String {
        val changeId = Uuid.random().toString()
        val selectedPathJson = buildJsonArray {
            for (node in nodes) {
                if (node.messages.isEmpty()) continue
                add(buildJsonObject {
                    put("nodeId", node.id.toString())
                    put("messageId", node.currentMessage.id.toString())
                })
            }
        }.toString()
        val changedNodeIdsJson = buildJsonArray {
            changedNodeIds.distinct().forEach { add(JsonPrimitive(it.toString())) }
        }.toString()

        conn.prepareStatement(
            """
            INSERT INTO conversation_sync_changes(
                change_id, conversation_id, parent_change_id, origin_device_id,
                change_kind, selected_path_json, changed_node_ids_json,
                local_revision, local_generation, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, changeId)
            ps.setString(2, conversationId.toString())
            if (parentChangeId == null) {
                ps.setNull(3, java.sql.Types.VARCHAR)
            } else {
                ps.setString(3, parentChangeId)
            }
            ps.setString(4, identityStore.deviceId)
            ps.setString(5, changeKind)
            ps.setString(6, selectedPathJson)
            ps.setString(7, changedNodeIdsJson)
            ps.setLong(8, localRevision)
            ps.setLong(9, localGeneration)
            ps.setLong(10, now)
            ps.executeUpdate()
        }

        conn.prepareStatement("UPDATE conversations SET head_change_id = ? WHERE id = ?").use { ps ->
            ps.setString(1, changeId)
            ps.setString(2, conversationId.toString())
            ps.executeUpdate()
        }
        return changeId
    }

    private fun listFoldersInTx(conn: Connection, assistantId: Uuid): List<DesktopFolder> = buildList {
        conn.prepareStatement(
            """
            SELECT id, assistant_id, name, sort_index, create_at
            FROM conversation_folder
            WHERE assistant_id = ?
            ORDER BY sort_index ASC, create_at ASC
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, assistantId.toString())
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    add(
                        DesktopFolder(
                            id = Uuid.parse(rs.getString(1)),
                            assistantId = Uuid.parse(rs.getString(2)),
                            name = rs.getString(3),
                            sortIndex = rs.getInt(4),
                            createAt = rs.getLong(5),
                        ),
                    )
                }
            }
        }
    }

    private fun loadFolderInTx(conn: Connection, folderId: Uuid): DesktopFolder? =
        conn.prepareStatement(
            "SELECT id, assistant_id, name, sort_index, create_at FROM conversation_folder WHERE id = ?",
        ).use { ps ->
            ps.setString(1, folderId.toString())
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                DesktopFolder(
                    id = Uuid.parse(rs.getString(1)),
                    assistantId = Uuid.parse(rs.getString(2)),
                    name = rs.getString(3),
                    sortIndex = rs.getInt(4),
                    createAt = rs.getLong(5),
                )
            }
        }

    private fun requireFolderBelongsToAssistantInTx(conn: Connection, folderId: Uuid, assistantId: Uuid) {
        val folder = loadFolderInTx(conn, folderId) ?: throw NotFoundException("Folder not found")
        if (folder.assistantId != assistantId) {
            throw BadRequestException("Folder belongs to another assistant")
        }
    }

    private fun pruneExpiredUndos(now: Long) {
        undoEntries.entries.removeIf { it.value.expiresAt <= now }
    }

    private fun emitListAndChange(conversationId: Uuid, assistantId: Uuid, kind: String, now: Long) {
        _events.tryEmit(DesktopStoreEvent.ConversationChanged(conversationId, assistantId, kind, now))
        _events.tryEmit(DesktopStoreEvent.ConversationListInvalidated(assistantId, now))
    }
}

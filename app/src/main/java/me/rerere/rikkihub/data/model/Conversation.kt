package me.rerere.rikkihub.data.model

import android.net.Uri
import androidx.core.net.toUri
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.AIAvatar
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.ContextCheckpointKind
import me.rerere.ai.ui.ContextCheckpointMetadata
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.InstantSerializer
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.projects.summaryMessage
import java.time.Instant
import java.util.regex.Pattern
import kotlin.uuid.Uuid

// Appending a reply, streaming its contents or adding alternatives to the original
// selection must not change the destination of a draft already being written.
private fun List<MessageNode>.selectedAlternatives(anchors: Set<Uuid> = emptySet()) = buildString {
    for (node in this@selectedAlternatives) {
        if (node.selectIndex != 0 || node.id in anchors) {
            append(node.id).append('/').append(node.currentMessage.id).append(';')
        }
    }
}

internal data class ReplyPoint(
    val chatId: Uuid,
    val generation: Long,
    val epoch: Long,
    val assistantId: Uuid,
    val questionNode: Uuid?,
    val question: Uuid?,
    val anchor: Uuid,
    val from: Uuid,
    val to: Uuid,
    val stamp: String,
)

@Serializable
data class Conversation(
    val id: Uuid = Uuid.random(),
    val assistantId: Uuid,
    val title: String = "",
    val messageNodes: List<MessageNode>,
    val chatSuggestions: List<String> = emptyList(),
    val isPinned: Boolean = false,
    @Serializable(with = InstantSerializer::class)
    val createAt: Instant = Instant.now(),
    @Serializable(with = InstantSerializer::class)
    val updateAt: Instant = Instant.now(),
    val customSystemPrompt: String? = null,
    val modeInjectionIds: Set<Uuid> = emptySet(),
    val lorebookIds: Set<Uuid> = emptySet(),
    val diceIds: Set<Uuid> = emptySet(),
    // Absolute path inside the workspace rootfs
    val workspaceCwd: String? = null,
    // 选了 workspaceCwd 时模型只看得到该目录；默认开
    val workspaceCwdScoped: Boolean = true,
    // 会话级工作区锁（默认开锁跟随助手；闭锁/损坏态独立于助手设置）
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    @Serializable(with = ChatWorkspaceSelectionSerializer::class)
    val workspaceSelection: ChatWorkspaceSelection = ChatWorkspaceSelection.Unlocked(),
    // 所属文件夹（助手内分组），null 表示未归入任何文件夹
    val folderId: Uuid? = null,
    // 酒馆会话状态：聊天变量、世界书计时状态、{{pick}} 重掷种子等。形状由 :tavern 决定，这里是不透明 JSON
    val tavernMetadata: JsonObject = JsonObject(emptyMap()),
    // 这个会话聊的角色；null = 没有角色（普通助手对话）
    val characterId: Uuid? = null,
    // 工作区 CLI 会话状态；null = 普通对话。只经 ChatService.updateSessionMetadata 写
    val cliSession: me.rerere.rikkihub.data.cli.ConversationCliSession? = null,
    // 本会话的压缩设置（档位、模板）；null = 全部跟随全局 Settings.compression
    val compression: me.rerere.rikkihub.data.ai.ConversationCompressionOverride? = null,
    val collaborationOverride: CollaborationConfig? = null,
    @Transient val subagents: SubagentPolicy = SubagentPolicy(),
    @Transient
    val newConversation: Boolean = false,
    /**
     * 持久乐观并发版本。内存态由 Room 行读入/持久时刷新；
     * 不序列化进备份/网络 payload（本地权威字段，仅为 Room 的 CAS 服务）。
     */
    @Transient
    val revision: Long = 0,
    /** 同 ID 删除-重建换代计数（ABA 防线；软删除 tombstone 时 +1）。 */
    @Transient
    val generation: Long = 0,
    /** 软删除 tombstone 时间戳（epoch millis）；null = 活跃。 */
    @Transient
    val deletedAt: Long? = null,
    @Transient val replyEpoch: Long = 0,
    @Transient val replyAnchorIds: Set<Uuid> = emptySet(),
) {
    @Transient
    private var pendingApprovalCache: Byte = 0

    internal val hasPendingApproval: Boolean
        get() {
            val cached = pendingApprovalCache.toInt()
            if (cached != 0) return cached == 2
            val computed = if (messageNodes is ReplyNodes) {
                messageNodes.historyPending || messageNodes.tail.hasPendingApproval
            } else {
                messageNodes.any { it.hasPendingApproval }
            }
            pendingApprovalCache = if (computed) 2 else 1
            return computed
        }

    val files: List<Uri>
        get() = localFileUrls().filter { it.startsWith("file:") }.map { it.toUri() }

    /**
     *  当前选中的 message
     */
    val currentMessages
        get(): List<UIMessage> {
            return messageNodes.map { node -> node.messages[node.selectIndex] }
        }

    fun getMessageNodeByMessage(message: UIMessage): MessageNode? {
        return messageNodes.firstOrNull { node -> node.messages.contains(message) }
    }

    fun getMessageNodeByMessageId(messageId: Uuid): MessageNode? {
        return messageNodes.firstOrNull { node -> node.messages.any { it.id == messageId } }
    }

    private class PathMemo(
        private val history: List<MessageNode>,
        val tailNodeId: Uuid,
        val tailMessageId: Uuid,
        val historyBranch: String,
        initialStamp: String? = null,
        initialKeyEntry: Pair<Set<Uuid>, String>? = null,
    ) {
        @Volatile
        private var stamp: String? = initialStamp

        @Volatile
        private var keyEntry: Pair<Set<Uuid>, String>? = initialKeyEntry

        fun stamp(): String {
            stamp?.let { return it }
            val computed = CliPrompts.hash(buildString {
                for (i in history.indices) {
                    if (i > 0) append(';')
                    val node = history[i]
                    append(node.id).append('/').append(node.currentMessage.id)
                }
                if (history.isNotEmpty()) append(';')
                append(tailNodeId).append('/').append(tailMessageId)
            })
            stamp = computed
            return computed
        }

        fun key(anchors: Set<Uuid>): String {
            if (anchors.isEmpty()) return historyBranch
            val existing = keyEntry
            if (existing != null && existing.first == anchors) return existing.second
            val snapshotAnchors = anchors.toSet()
            val computed = buildString {
                for (node in history) {
                    if (node.selectIndex != 0 || node.id in snapshotAnchors) {
                        append(node.id).append('/').append(node.currentMessage.id).append(';')
                    }
                }
                if (tailNodeId in snapshotAnchors) {
                    append(tailNodeId).append('/').append(tailMessageId).append(';')
                }
            }
            keyEntry = snapshotAnchors to computed
            return computed
        }

        fun inheritFrom(other: PathMemo) {
            if (stamp == null) other.stamp?.let { stamp = it }
            if (keyEntry == null) other.keyEntry?.let { keyEntry = it }
        }
    }

    private class ReplyNodes(
        val history: List<MessageNode>,
        val tail: MessageNode,
        val historyPending: Boolean = history.any { it.hasPendingApproval },
        val branch: String = history.selectedAlternatives(),
        val pathMemo: PathMemo = PathMemo(
            history = history,
            tailNodeId = tail.id,
            tailMessageId = tail.currentMessage.id,
            historyBranch = branch,
        ),
    ) : AbstractList<MessageNode>(), RandomAccess {
        init {
            require(history !is ReplyNodes) { "ReplyNodes history must be flat" }
            require(tail.selectIndex == 0 && tail.messages.size == 1) {
                "ReplyNodes tail must be a single selected message"
            }
        }

        override val size = history.size + 1
        override fun get(index: Int) = if (index == history.size) tail else history[index]
        override fun equals(other: Any?): Boolean = when {
            other === this -> true
            other !is List<*> -> false
            size != other.size -> false
            other is ReplyNodes && history === other.history -> tail == other.tail
            else -> super.equals(other)
        }
    }

    @Transient
    @Volatile
    private var branchCache: String? = null

    internal val selectedBranch: String
        get() = (messageNodes as? ReplyNodes)?.branch ?: branchCache
            ?: messageNodes.selectedAlternatives().also { branchCache = it }

    @Transient @Volatile private var pathKeyCache: String? = null
    @Transient @Volatile private var pathStampCache: String? = null

    // A sibling can become index zero after a deletion. Drafts follow the selected IDs.
    internal val replyPathKey: String
        get() {
            val nodes = messageNodes
            if (nodes is ReplyNodes) return nodes.pathMemo.key(replyAnchorIds)
            if (replyAnchorIds.isEmpty()) return selectedBranch
            return pathKeyCache ?: nodes.selectedAlternatives(replyAnchorIds).also { pathKeyCache = it }
        }

    internal val replyPathStamp: String
        get() {
            val nodes = messageNodes
            if (nodes is ReplyNodes) return nodes.pathMemo.stamp()
            return pathStampCache
                ?: CliPrompts.hash(nodes.joinToString(";") { "${it.id}/${it.currentMessage.id}" })
                    .also { pathStampCache = it }
        }

    internal val replyHistory: List<MessageNode>? get() = (messageNodes as? ReplyNodes)?.history

    /**
     * Wraps a verified single-message assistant tail in [ReplyNodes] once so subsequent frames
     * update in O(1) without copying the history prefix. Never copies [pendingApprovalCache].
     */
    internal fun shareSingleReplyTail(nodeId: Uuid, selectedId: Uuid): Conversation {
        val nodes = messageNodes
        if (nodes.isEmpty()) return this
        val tail = nodes.last()
        if (tail.id != nodeId || tail.selectIndex != 0 || tail.messages.size != 1) return this
        val message = tail.messages[0]
        if (message.role != MessageRole.ASSISTANT || message.id != selectedId) return this
        if (nodes is ReplyNodes) return this
        val history = List(nodes.size - 1) { nodes[it] }
        if (!history.none { it.id == tail.id }) return this
        val branch = history.selectedAlternatives()
        val memo = PathMemo(
            history = history,
            tailNodeId = tail.id,
            tailMessageId = selectedId,
            historyBranch = branch,
            initialStamp = pathStampCache,
            initialKeyEntry = pathKeyCache?.takeIf { replyAnchorIds.isNotEmpty() }
                ?.let { replyAnchorIds.toSet() to it },
        )
        return copy(
            messageNodes = ReplyNodes(
                history = history,
                tail = tail,
                branch = branch,
                pathMemo = memo,
            ),
        )
    }

    /**
     * Inherits cached reply path stamp/key across metadata-only [copy] calls when the path is
     * guaranteed identical. Never copies [pendingApprovalCache].
     */
    internal fun inheritReplyPathFrom(source: Conversation): Conversation {
        if (this === source) return this
        val targetNodes = messageNodes
        val sourceNodes = source.messageNodes
        val samePath = targetNodes === sourceNodes || (
            targetNodes is ReplyNodes &&
                sourceNodes is ReplyNodes &&
                targetNodes.history === sourceNodes.history &&
                targetNodes.tail.id == sourceNodes.tail.id &&
                targetNodes.tail.currentMessage.id == sourceNodes.tail.currentMessage.id
            )
        if (!samePath) return this
        if (targetNodes is ReplyNodes && sourceNodes is ReplyNodes) {
            if (targetNodes.pathMemo !== sourceNodes.pathMemo) {
                targetNodes.pathMemo.inheritFrom(sourceNodes.pathMemo)
            }
        } else {
            source.branchCache?.let { if (branchCache == null) branchCache = it }
            source.pathStampCache?.let { if (pathStampCache == null) pathStampCache = it }
            if (replyAnchorIds == source.replyAnchorIds) {
                source.pathKeyCache?.let { if (pathKeyCache == null) pathKeyCache = it }
            }
        }
        return this
    }

    /** Share only this turn's flat history, never the previous frame. */
    internal fun updateStreamReply(history: List<MessageNode>, reply: UIMessage): Conversation {
        val nodes = messageNodes
        if (nodes is ReplyNodes && nodes.tail.currentMessage.id == reply.id &&
            (nodes.history === history || nodes.size > history.size)
        ) {
            if (nodes.tail.currentMessage === reply) return this
            val tail = nodes.tail.copy(messages = listOf(reply))
            return copy(
                messageNodes = ReplyNodes(nodes.history, tail, nodes.historyPending, nodes.branch, nodes.pathMemo),
            ).inheritReplyPathFrom(this)
        }

        // A different task may have appended a question since this reply began, or a favourite flattened ReplyNodes.
        if (nodes.size > history.size) {
            val index = nodes.indexOfLast { node -> node.messages.any { it.id == reply.id } }
            if (index >= 0) {
                val node = nodes[index]
                if (node.selectIndex in node.messages.indices && node.messages[node.selectIndex] === reply) return this
                val updated = node.copy(messages = node.messages.map { if (it.id == reply.id) reply else it })
                if (index == nodes.lastIndex && updated.selectIndex == 0 && updated.messages.size == 1) {
                    val flatHistory = when {
                        nodes is ReplyNodes -> nodes.history
                        index == history.size && history !is ReplyNodes &&
                            (0 until index).all { nodes[it] === history[it] } -> history
                        else -> List(index) { nodes[it] }
                    }
                    if (flatHistory.none { it.id == updated.id }) {
                        val branch = flatHistory.selectedAlternatives()
                        val memo = PathMemo(
                            history = flatHistory,
                            tailNodeId = updated.id,
                            tailMessageId = updated.currentMessage.id,
                            historyBranch = branch,
                            initialStamp = pathStampCache,
                            initialKeyEntry = pathKeyCache?.takeIf { replyAnchorIds.isNotEmpty() }
                                ?.let { replyAnchorIds.toSet() to it },
                        )
                        return copy(
                            messageNodes = ReplyNodes(
                                history = flatHistory,
                                tail = updated,
                                branch = branch,
                                pathMemo = memo,
                            ),
                        ).inheritReplyPathFrom(this)
                    }
                }
                return copy(messageNodes = nodes.toMutableList().apply { set(index, updated) })
            }
        }
        // Resolve the first frame and any intervening edit, branch or favourite through the usual id-based merge.
        val merged = updateCurrentMessages(history.map { it.currentMessage } + reply)
        val result = merged.messageNodes
        if (result.size != history.size + 1 || result.last().messages.singleOrNull() !== reply ||
            history.indices.any { result[it] !== history[it] }
        ) return merged
        val flatHistory = if (history is ReplyNodes) history.toList() else history
        val tail = result.last()
        if (!flatHistory.none { it.id == tail.id }) return merged
        return merged.copy(messageNodes = ReplyNodes(flatHistory, tail))
    }

    /**
     * 把生成循环的消息列表（发起时的当前分支 + 新生成的消息）写回节点。
     *
     * 消息按 id 找节点，而不是按下标：生成期间用户可能删掉前面的消息，下标整体前移，按下标写会把
     * 删掉的消息当成新分支塞进别的节点、把回复写进错误的节点。找不到的消息分两种：后面还有在场的消息时，
     * 它是生成期间被删掉的，跳过不写回；排在所有在场消息之后的是新生成的，放进上一条消息所在节点的
     * 下一个节点（重新生成时成为新分支），没有下一个节点就追加。写到的最后一个节点之后的节点去掉
     * （从中间重新生成时，后面的对话随之截断）。
     */
    fun updateCurrentMessages(messages: List<UIMessage>): Conversation {
        val oldNodes = this.messageNodes

        // 流式更新只在末尾追加/改写，前部节点引用不变，整体复用避免每 chunk 重建。
        var prefixEnd = 0
        while (prefixEnd < messages.size && prefixEnd < oldNodes.size &&
            oldNodes[prefixEnd].let {
                it.selectIndex in it.messages.indices && it.messages[it.selectIndex] === messages[prefixEnd]
            }
        ) {
            prefixEnd++
        }
        if (prefixEnd == messages.size) return this

        // 只在消息不在原位时才建 id 索引；新节点只会追加在末尾，已有节点的下标不会变
        var nodeIndexById: Map<Uuid, Int>? = null
        fun nodeIndexOf(id: Uuid, expected: Int): Int {
            if (expected in oldNodes.indices && oldNodes[expected].messages.any { it.id == id }) return expected
            val index = nodeIndexById ?: buildMap {
                oldNodes.forEachIndexed { nodeIndex, node -> node.messages.forEach { putIfAbsent(it.id, nodeIndex) } }
            }.also { nodeIndexById = it }
            return index[id] ?: -1
        }

        // 最后一条还在会话里的消息；它之前找不到的消息是被删掉的，之后的是新生成的
        var lastPresent = prefixEnd - 1
        for (index in messages.indices.reversed()) {
            if (index < prefixEnd) break
            if (nodeIndexOf(messages[index].id, index) >= 0) {
                lastPresent = index
                break
            }
        }

        val newNodes = ArrayList<MessageNode>(maxOf(messages.size, oldNodes.size))
        newNodes.addAll(oldNodes)
        // 上一条写回的消息所在的节点
        var anchor = prefixEnd - 1
        var minTouchedIndex = Int.MAX_VALUE

        for (index in prefixEnd until messages.size) {
            val message = messages[index]
            val found = if (index <= lastPresent) nodeIndexOf(message.id, index) else -1
            if (found < 0 && index <= lastPresent) continue // 生成期间被删掉了

            val nodeIndex = if (found >= 0) found else anchor + 1
            if (nodeIndex < minTouchedIndex) minTouchedIndex = nodeIndex
            val node = newNodes.getOrNull(nodeIndex) ?: message.toMessageNode().also { newNodes.add(it) }

            val newMessages = node.messages.toMutableList()
            var newMessageIndex = node.selectIndex
            val sameIdIndex = node.messages.indexOfFirst { it.id == message.id }
            when {
                // 同 id 候选可能出现在其他分支（重试共享 id），优先比对当前选中分支。
                sameIdIndex == node.selectIndex -> {
                    newMessages[node.selectIndex] = message
                }

                sameIdIndex >= 0 -> {
                    newMessages[sameIdIndex] = message
                }

                else -> {
                    newMessages.add(message)
                    newMessageIndex = newMessages.lastIndex
                }
            }

            newNodes[nodeIndex] = node.copy(
                messages = newMessages,
                selectIndex = newMessageIndex
            )
            anchor = nodeIndex
        }

        // 写到的最后一个节点之后的不要了
        if (anchor + 1 < newNodes.size) newNodes.subList(anchor + 1, newNodes.size).clear()

        return this.copy(
            messageNodes = newNodes
        ).also { updated ->
            if (this.pendingApprovalCache == 1.toByte()) {
                val checkFrom = minOf(prefixEnd, minTouchedIndex).coerceAtLeast(0)
                val tailPending = (checkFrom until newNodes.size).any { newNodes[it].hasPendingApproval }
                updated.pendingApprovalCache = if (tailPending) 2 else 1
            }
        }
    }

    companion object {
        fun ofId(
            id: Uuid,
            assistantId: Uuid = DEFAULT_ASSISTANT_ID,
            messages: List<MessageNode> = emptyList(),
            newConversation: Boolean = false
        ) = Conversation(
            id = id,
            assistantId = assistantId,
            messageNodes = messages,
            newConversation = newConversation,
        )
    }
}

@Serializable
data class MessageNode(
    val id: Uuid = Uuid.random(),
    val messages: List<UIMessage>,
    val selectIndex: Int = 0,
    @Transient
    val isFavorite: Boolean = false,
    // Only populated by the database decoder. Never accept local extension fields from a client.
    @Transient
    internal val storedExtensions: Map<Uuid, JsonObject> = emptyMap(),
) {
    @Transient
    internal val hasPendingApproval: Boolean =
        selectIndex in messages.indices &&
            messages[selectIndex].parts.any { it is UIMessagePart.Tool && it.isPending }

    val currentMessage get() = if (messages.isEmpty() || selectIndex !in messages.indices) {
        throw IllegalStateException("MessageNode has no valid current message: messages.size=${messages.size}, selectIndex=$selectIndex")
    } else {
        messages[selectIndex]
    }

    val role get() = messages.firstOrNull()?.role ?: MessageRole.USER

    companion object {
        fun of(message: UIMessage) = MessageNode(
            messages = listOf(message),
            selectIndex = 0
        )
    }
}

fun UIMessage.toMessageNode(): MessageNode {
    return MessageNode(
        messages = listOf(this),
        selectIndex = 0
    )
}

/**
 * 最近一次回复结束时的上下文占用（token），取不到时返回 null。
 * 之后又插入了压缩检查点的话，记录的占用已经过时，同样返回 null；压缩时保留的最近几条留在检查点之后，
 * 但它们是压缩前生成的，按创建时间也算过时。
 */
fun Conversation.lastContextTokens(): Int? {
    val replyIndex = messageNodes.indexOfLast { it.currentMessage.role == MessageRole.ASSISTANT }
    if (replyIndex < 0) return null
    val reply = messageNodes[replyIndex].currentMessage
    val tokens = reply.contextTokens() ?: return null
    val checkpointIndex = messageNodes.indexOfLast { it.currentMessage.isContextCheckpoint }
    if (checkpointIndex > replyIndex) return null
    if (checkpointIndex >= 0 && reply.createdAt < messageNodes[checkpointIndex].currentMessage.createdAt) return null
    return tokens
}

/** 精确指向某条消息内指定下标的待审批工具卡片，避免重复或空 `toolCallId` 误命中。 */
data class PendingToolRef(
    val messageId: Uuid,
    val partIndex: Int,
    val tool: UIMessagePart.Tool,
)

/** 当前分支上等待用户审批的工具调用（带精确 messageId + partIndex）。 */
internal val Conversation.pendingToolRefs: List<PendingToolRef>
    get() {
        if (!hasPendingApproval) return emptyList()
        return buildList {
            for (node in messageNodes) {
                if (!node.hasPendingApproval) continue
                val message = node.currentMessage
                message.parts.forEachIndexed { idx, part ->
                    if (part is UIMessagePart.Tool && part.isPending) add(PendingToolRef(message.id, idx, part))
                }
            }
        }
    }

/**
 * 在 [afterNodeId] 节点之后插入压缩检查点（一条带标记的摘要用户消息，或清空上下文空检查点）；
 * 该节点已不存在时返回 null。原有消息、分支和附件都保留，删除这条摘要即撤销压缩。
 */
internal fun Conversation.insertContextCheckpoint(
    afterNodeId: Uuid,
    summary: String,
    meta: ContextCheckpointMetadata? = null,
    checkpointNodeId: Uuid = Uuid.random(),
    checkpointMessageId: Uuid = Uuid.random(),
): Conversation? {
    val index = messageNodes.indexOfFirst { it.id == afterNodeId }
    if (index == -1) return null
    val checkpointMessage = if (meta?.kind == ContextCheckpointKind.CLEAR && summary.isBlank()) {
        UIMessage(
            id = checkpointMessageId,
            role = MessageRole.USER,
            parts = emptyList(),
            isContextCheckpoint = true,
            checkpointMeta = meta,
        )
    } else {
        summaryMessage(summary, index).copy(
            id = checkpointMessageId,
            isContextCheckpoint = true,
            checkpointMeta = meta,
        )
    }
    val checkpoint = MessageNode(
        id = checkpointNodeId,
        messages = listOf(checkpointMessage),
        selectIndex = 0,
    )
    return copy(
        messageNodes = messageNodes.subList(0, index + 1) + checkpoint +
            messageNodes.subList(index + 1, messageNodes.size),
    )
}

/** 在当前会话末尾追加一条「清空上下文」空检查点（只截断，不总结）。 */
internal fun Conversation.appendClearContextCheckpoint(meta: ContextCheckpointMetadata): Conversation {
    val checkpoint = UIMessage(
        role = MessageRole.USER,
        parts = emptyList(),
        isContextCheckpoint = true,
        checkpointMeta = meta.copy(kind = ContextCheckpointKind.CLEAR),
    ).toMessageNode()
    return copy(messageNodes = messageNodes + checkpoint)
}

/**
 * 给还没有模型快照的消息补上快照，没有可补的消息时原样返回。
 *
 * 在保存会话时调用：新生成的消息由此带上快照，引入快照之前的旧消息也在会话下次保存时补齐。
 * 模型已经被删除的旧消息无从补起，保持原样。
 */
fun Conversation.fillModelSnapshots(settings: Settings): Conversation {
    val models = buildMap<Uuid, Pair<Model, AIAvatar?>> {
        for (provider in settings.providers) {
            for (model in provider.models) {
                put(model.id, model to provider.avatar)
            }
        }
    }
    if (models.isEmpty()) return this
    val nodes = messageNodes.map { node ->
        val messages = node.messages.map { it.fillModelSnapshot(models) }
        if (messages == node.messages) node else node.copy(messages = messages)
    }
    return if (nodes == messageNodes) this else copy(messageNodes = nodes)
}

private fun UIMessage.fillModelSnapshot(models: Map<Uuid, Pair<Model, AIAvatar?>>): UIMessage {
    if (modelSnapshot != null) return this
    val (model, providerAvatar) = modelId?.let(models::get) ?: return this
    return copy(
        modelSnapshot = ModelSnapshot(
            modelId = model.modelId,
            displayName = model.displayName,
            avatar = model.avatar,
            providerAvatar = providerAvatar,
        )
    )
}

internal fun Conversation.localFileUrls(): Set<String> = buildSet {
    addLocalFileUrls(this@localFileUrls)
}

internal fun List<UIMessagePart>.localFileUrls(): Set<String> = buildSet {
    addLocalFileUrls(this@localFileUrls)
}

/** 收集单条消息的本地文件引用（正文附件 + 模型/供应商头像快照路径）。 */
internal fun MutableSet<String>.addLocalFileUrls(message: UIMessage) {
    addLocalFileUrls(message.parts)
    message.modelSnapshot?.avatar?.imagePathOrNull?.let(::add)
    message.modelSnapshot?.providerAvatar?.imagePathOrNull?.let(::add)
}

/** 未选中的消息分支也要保护，嵌套工具和重复引用沿用首次出现的顺序。 */
internal fun MutableSet<String>.addLocalFileUrls(conversation: Conversation) {
    for (node in conversation.messageNodes) {
        for (i in node.messages.indices) addLocalFileUrls(node.messages[i])
    }
}

@Suppress("DEPRECATION") // ToolResult/ToolCall 旧件在持久消息中仍可能出现
internal fun MutableSet<String>.addLocalFileUrls(parts: List<UIMessagePart>) {
    for (i in parts.indices) {
        val url = when (val part = parts[i]) {
            is UIMessagePart.Image -> part.url
            is UIMessagePart.Document -> part.url
            is UIMessagePart.Video -> part.url
            is UIMessagePart.Audio -> part.url
            is UIMessagePart.Tool -> {
                addLocalFileUrls(part.output)
                // 工具入参 JSON 字符串里可能嵌 file:// 引用（如读图工具）
                addLocalFileUrlsFromText(part.input)
                continue
            }

            is UIMessagePart.ServerTool -> {
                part.input?.let { addLocalFileUrlsFromText(it.toString()) }
                part.output?.let { addLocalFileUrlsFromText(it.toString()) }
                continue
            }

            is UIMessagePart.ToolResult -> {
                addLocalFileUrlsFromText(part.content.toString())
                continue
            }

            is UIMessagePart.ToolCall -> {
                addLocalFileUrlsFromText(part.arguments)
                continue
            }

            is UIMessagePart.Text, is UIMessagePart.Notice, is UIMessagePart.Reasoning, UIMessagePart.Search -> continue
        }
        if (url.startsWith("file://")) add(url)
    }
}

// 保守地从 JSON/文本中提取 file:// 引用：误报只是多保护一个文件，不会误删。
private val LOCAL_FILE_URL_IN_TEXT_REGEX = Pattern.compile("file://[^\"'\\s\\\\]+")

private fun MutableSet<String>.addLocalFileUrlsFromText(text: String) {
    if ("file://" !in text) return
    val matches = LOCAL_FILE_URL_IN_TEXT_REGEX.matcher(text)
    while (matches.find()) add(matches.group())
}

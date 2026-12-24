package me.rerere.rikkihub.data.repository

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeRunLogStore
import me.rerere.rikkihub.data.cli.AgyPendingTurn
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.entity.FavoriteEntity
import me.rerere.rikkihub.data.db.entity.MessageNodeEntity
import me.rerere.rikkihub.data.db.entity.OperationReceiptEntity
import me.rerere.rikkihub.data.db.entity.ReplyChoiceEntity
import me.rerere.rikkihub.data.db.entity.ReplyTailEntity
import me.rerere.rikkihub.data.db.entity.ReplyTailNodeEntity
import me.rerere.rikkihub.data.db.entity.decodeStoredMessages
import me.rerere.rikkihub.data.favorite.NodeFavoriteAdapter
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.ReplyPoint
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.repository.ConversationRepository.DeletionImpact
import me.rerere.rikkihub.data.sync.detachedForWorkspaceChange
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.hasRestrictedAgyHistory
import me.rerere.rikkihub.service.withAgyHistoryLinks
import me.rerere.rikkihub.utils.JsonInstant
import java.security.MessageDigest
import kotlin.uuid.Uuid

internal data class ReplyPlan(
    val current: Conversation,
    val target: Conversation,
    val point: ReplyPoint,
    val operation: Uuid?,
    val sourceKey: String?,
    val targetKey: String?,
    val stamp: String,
    val regenerate: Boolean,
    val attempts: List<Uuid> = listOf(point.to),
)

internal data class Deletion(
    val token: Uuid,
    val generation: Long,
    val expires: Long,
    val digest: String,
    val affected: Set<Uuid>,
)

internal fun replyConflict(): Nothing = throw MutationConflictException("Reply path changed")

// A checkpoint owned by this attempt is allowed to change between preparation and publication.
internal fun Conversation.replyStamp(
    point: ReplyPoint, replacement: String? = null, attempts: List<Uuid> = listOf(point.to),
): String {
    val hash = MessageDigest.getInstance("SHA-256")
    fun add(value: String) {
        val bytes = value.encodeToByteArray()
        hash.update("${bytes.size}:".encodeToByteArray())
        hash.update(bytes)
    }
    add(assistantId.toString())
    for (node in messageNodes) {
        add(node.id.toString())
        add(node.currentMessage.id.toString())
        for (message in node.messages) {
            if (node.id == point.anchor && message.id in attempts && point.from != point.to ||
                node.id == point.questionNode && message.id.toString() == replacement
            ) continue
            add(JsonInstant.encodeToString(message))
            node.storedExtensions[message.id]?.let { add(it.toString()) }
        }
    }
    add(ContextJournal.replyPolicy(this).orEmpty())
    cliSession?.let {
        add(JsonInstant.encodeToString(it.agyQuestionByAnswer))
        add(JsonInstant.encodeToString(it.agyCarriedByQuestion))
        add(JsonInstant.encodeToString(it.agyHistoryCopies))
        add(JsonInstant.encodeToString(it.agyCarried))
        add(JsonInstant.encodeToString(it.agyPartlyCarried))
        add(JsonInstant.encodeToString(it.agyOmitted))
        if (it.agyFragmentCopies.isNotEmpty()) add(JsonInstant.encodeToString(it.agyFragmentCopies))
    }
    return hash.digest().toHexString()
}

// A transaction-local view. Only the affected membership lists change. The messages themselves
// stay in message_node, including when an ancestor and a descendant are switched together.
internal class ReplyPaths private constructor(
    private val db: AppDatabase,
    chat: Conversation,
    private val previous: Map<String, ReplyTailEntity>,
    private val oldChoices: Map<Pair<String, String>, String>,
    private val oldMembers: Map<String, List<ReplyTailNodeEntity>>,
) {
    private val id = chat.id.toString()
    private val dao = db.messageNodeDao()
    private val tails = previous.toMutableMap()
    val anchorIds get() = tails.values.filter { it.undoToken == null }.mapTo(hashSetOf()) { Uuid.parse(it.anchorNodeId) }
    val original = chat.copy(replyAnchorIds = anchorIds)
    private val choices = oldChoices.toMutableMap()
    private val members = oldMembers.toMutableMap()
    private val owners = oldMembers.values.flatten().associate { it.nodeId to it.tailId }
    private val outgoing = linkedMapOf<String, Conversation>()
    internal data class Loaded(val position: Int, val selection: Int, val node: MessageNode)
    private val incoming = linkedMapOf<String, Loaded>()
    private val changedPolicies = mutableListOf<String>()
    private var visible = original
    var targetKey: String? = null
        private set
    private var sourceKey = original.cliSession?.agyRevision
    private var favorites: Set<Uuid>? = null

    val parkedIds get() = members.values.flatten().mapTo(hashSetOf()) { it.nodeId }
    val loaded get() = incoming.values
    val policies get() = changedPolicies

    companion object {
        suspend fun read(db: AppDatabase, chat: Conversation): ReplyPaths {
            val dao = db.messageNodeDao()
            val id = chat.id.toString()
            val tails = dao.tails(id).associateBy { it.tailId }
            val choices = dao.choices(id).associate { (it.anchorNodeId to it.answerId) to it.tailId }
            val members = dao.members(id).groupBy { it.tailId }
            for ((key, tail) in tails) {
                val rows = members[key].orEmpty()
                if (rows.size != (tail.parkedCount ?: 0) || rows.indices.any { rows[it].ordinal != it }) replyConflict()
            }
            if (members.keys.any { it !in tails } || choices.any { (key, tail) -> tails[tail]?.anchorNodeId != key.first }) {
                replyConflict()
            }
            val paths = ReplyPaths(db, chat, tails, choices, members)
            if (tails.isNotEmpty()) {
                val checked = hashSetOf<String>()
                val active = chat.messageNodes.associateBy { it.id.toString() }
                for (tail in tails.values) {
                    if (tail.undoToken != null) continue
                    val seen = hashSetOf<String>()
                    var anchor = tail.anchorNodeId
                    while (anchor !in checked) {
                        if (!seen.add(anchor)) replyConflict()
                        val owner = paths.owners[anchor]
                        if (owner == null) {
                            paths.validateAnchor(active[anchor] ?: replyConflict())
                            break
                        }
                        anchor = tails.getValue(owner).anchorNodeId
                    }
                    checked += seen
                }
            }
            return paths
        }
    }

    private fun choice(node: MessageNode): String? = choices[node.id.toString() to node.currentMessage.id.toString()]

    private fun validateAnchor(
        node: MessageNode,
        alternatives: List<ReplyTailEntity> = tails.values.filter { it.anchorNodeId == node.id.toString() && it.undoToken == null },
    ) {
        val anchor = node.id.toString()
        if (alternatives.isEmpty()) return
        val selected = alternatives.singleOrNull { it.parkedCount == null } ?: replyConflict()
        if (choice(node) != selected.tailId || selected.lastAnswerId != node.currentMessage.id.toString()) replyConflict()
        val versions = node.messages.mapTo(hashSetOf()) { it.id.toString() }
        if (alternatives.any { it.lastAnswerId !in versions || choices[anchor to it.lastAnswerId] != it.tailId } ||
            versions.any { choices[anchor to it] == null }
        ) replyConflict()
    }

    private suspend fun readTail(tail: ReplyTailEntity): List<MessageNode> {
        val rows = members[tail.tailId].orEmpty()
        if (tail.parkedCount != rows.size || tail.undoToken != null) replyConflict()
        if (rows.isEmpty()) return emptyList()
        val starred = favorites ?: db.favoriteDao().getFavoriteNodeIdsOfConversation(id)
            .mapNotNullTo(hashSetOf(), Uuid::parseOrNull).also { favorites = it }
        val nodes = ArrayList<MessageNode>(rows.size)
        while (nodes.size < rows.size) {
            val page = dao.getTailNodesPaged(id, tail.tailId, 16, nodes.size)
            if (page.isEmpty()) replyConflict()
            for (row in page) {
                if (row.id != rows.getOrNull(nodes.size)?.nodeId || row.conversationId != id) replyConflict()
                val node = decodeNodeOrSkip(row, starred) { replyConflict() } ?: replyConflict()
                if (row.selectIndex !in node.messages.indices) replyConflict()
                validateAnchor(node)
                incoming[row.id] = Loaded(row.nodeIndex, row.selectIndex, node)
                nodes += node
            }
        }
        return nodes
    }

    suspend fun locate(nodeId: Uuid, messageId: Uuid?): Conversation? {
        val chain = mutableListOf<ReplyTailEntity>()
        val seen = hashSetOf<String>()
        var anchor = nodeId.toString()
        while (true) {
            val owner = owners[anchor] ?: break
            if (!seen.add(owner)) replyConflict()
            val tail = tails[owner] ?: replyConflict()
            if (tail.undoToken != null) return null
            chain += tail
            anchor = tail.anchorNodeId
        }
        for (tail in chain.asReversed()) {
            select(Uuid.parse(tail.anchorNodeId), Uuid.parse(tail.lastAnswerId))
        }
        val node = visible.messageNodes.firstOrNull { it.id == nodeId } ?: return null
        if (messageId != null && messageId != node.currentMessage.id) {
            if (node.messages.none { it.id == messageId }) return null
            select(nodeId, messageId)
        }
        return visible
    }

    suspend fun plan(
        point: ReplyPoint, operation: Uuid?, checkpointed: Boolean = false, attempts: List<Uuid> = listOf(point.to),
    ): ReplyPlan {
        if (point.chatId != original.id || point.assistantId != original.assistantId ||
            point.generation != original.generation || point.epoch != original.replyEpoch
        ) replyConflict()
        val path = locate(point.anchor, null) ?: replyConflict()
        val index = path.messageNodes.indexOfFirst { it.id == point.anchor }
        val node = path.messageNodes[index]
        validateAnchor(node)
        if (node.currentMessage.id != point.from) replyConflict()
        val missing = node.messages.none { it.id == point.to }
        val turn = operation?.let { dao.turn(id, it.toString()) }
        val regenerate = missing || checkpointed || operation != null && point.questionNode != null
        if (regenerate) {
            if (path !== original || node.role != MessageRole.ASSISTANT || point.question == null ||
                path.messageNodes.take(index).none { it.id == point.questionNode && it.currentMessage.id == point.question }
            ) replyConflict()
            visible = path.copy(messageNodes = path.messageNodes.take(index + 1))
        } else if (point.to != point.from) select(point.anchor, point.to)
        val stamp = original.replyStamp(point, turn?.replacementQuestionId, attempts)
        return ReplyPlan(original, visible, point, operation, sourceKey, targetKey, stamp, regenerate, attempts)
    }

    private suspend fun select(nodeId: Uuid, answerId: Uuid) {
        val before = visible
        val nodes = before.messageNodes
        val index = nodes.indexOfFirst { it.id == nodeId }
        val old = nodes.getOrNull(index) ?: replyConflict()
        val version = old.messages.indexOfFirst { it.id == answerId }
        if (version < 0) replyConflict()
        val next = old.copy(selectIndex = version)
        val source = choice(old)?.let { tails.getValue(it) }
        val target = choice(next)?.let { tails.getValue(it) }
        if (source?.tailId == target?.tailId) {
            if (target != null) {
                targetKey = target.localSourceKey
                tails[target.tailId] = target.copy(lastAnswerId = answerId.toString())
            }
            visible = before.copy(messageNodes = nodes.toMutableList().apply { set(index, next) })
            return
        }
        if (source == null || source.parkedCount != null || source.undoToken != null || target == null) replyConflict()
        val restored = readTail(target)
        val prefix = nodes.take(index).toMutableList()
        val questionIndex = prefix.indexOfFirst {
            it.id.toString() == source.pairedQuestionNodeId && it.currentMessage.id.toString() == source.pairedQuestionId
        }
        val question = prefix.getOrNull(questionIndex)
        val parked = nodes.drop(index + 1)
        outgoing[source.tailId] = before.copy(messageNodes = buildList {
            // A reroll's paired question precedes the anchor. Its other versions belong to other paths.
            if (question != null) add(question.copy(messages = listOf(question.currentMessage), selectIndex = 0))
            add(old)
            addAll(parked)
        })
        val key = if (outgoing.size == 1) sourceKey else targetKey
        tails[source.tailId] = source.copy(
            parkedCount = parked.size, lastAnswerId = old.currentMessage.id.toString(),
            localSourceKey = if (key == null || source.localSourceKey?.substringBefore(':') == key) source.localSourceKey else key,
        )
        members[source.tailId] = parked.mapIndexed { ordinal, node ->
            ReplyTailNodeEntity(id, node.id.toString(), source.tailId, ordinal)
        }
        members.remove(target.tailId)
        tails[target.tailId] = target.copy(parkedCount = null, lastAnswerId = answerId.toString())
        targetKey = target.localSourceKey
        if (question != null && target.pairedQuestionNodeId == source.pairedQuestionNodeId) {
            val position = question.messages.indexOfFirst { it.id.toString() == target.pairedQuestionId }
            if (position >= 0) prefix[questionIndex] = question.copy(selectIndex = position)
        }
        val chat = before.copy(messageNodes = prefix + next + restored, replyAnchorIds = anchorIds)
        visible = chat.restoreContext(before, target)
    }

    // Pre-existing alternatives (including text edits) all address the one legacy continuation.
    private fun registerAnswer(node: MessageNode, point: ReplyPoint, question: Uuid?) {
        val anchor = node.id.toString()
        if (choice(node) == null) {
            val originalTail = ReplyTailEntity(
                id, Uuid.random().toString(), anchor, point.from.toString(), null,
                point.questionNode?.toString(), point.question?.toString(), sourceKey,
            )
            tails[originalTail.tailId] = originalTail
            for (message in node.messages) {
                if (message.id != point.to) choices[anchor to message.id.toString()] = originalTail.tailId
            }
        }
        val key = anchor to point.to.toString()
        val existing = choices[key]
        if (existing != null) {
            val target = tails.getValue(existing)
            if (target.parkedCount != 0 || target.undoToken != null || target.lastAnswerId != point.to.toString()) replyConflict()
            tails[existing] = target.copy(pairedQuestionId = question?.toString())
            return
        }
        val tail = ReplyTailEntity(
            id, Uuid.random().toString(), anchor, point.to.toString(), 0,
            point.questionNode?.toString(), question?.toString(),
        )
        tails[tail.tailId] = tail
        choices[key] = tail.tailId
    }

    suspend fun archive(point: ReplyPoint, pending: AgyPendingTurn, reply: UIMessage): Conversation {
        val anchor = point.anchor.toString()
        val owner = owners[anchor]
        if (owner != null && tails.getValue(owner).undoToken != null) replyConflict()
        val old = if (owner == null) {
            original.messageNodes.firstOrNull { it.id == point.anchor } ?: replyConflict()
        } else {
            val row = dao.getOriginalNodeById(id, anchor) ?: replyConflict()
            val node = decodeNodeOrSkip(row, emptySet()) { replyConflict() } ?: replyConflict()
            if (row.selectIndex !in node.messages.indices) replyConflict()
            node
        }
        if (old.currentMessage.id == reply.id || old.messages.none { it.id == point.from } ||
            old.messages.any { it.id == reply.id && it.stopped != null }
        ) replyConflict()
        validateAnchor(old)
        val question = dao.getOriginalNodeById(id, point.questionNode.toString()) ?: replyConflict()
        if (decodeStoredMessages(question.messages).none { it.id == pending.questionId }) {
            replyConflict()
        }
        val prior = old.messages.indexOfFirst { it.id == reply.id }
        val messages = old.messages.toMutableList()
        if (prior < 0) messages.add(reply) else messages[prior] = reply
        val updated = old.copy(messages = messages)
        sourceKey = null
        registerAnswer(old, point.copy(from = old.currentMessage.id), pending.questionId)
        val key = choices.getValue(anchor to reply.id.toString())
        tails[key] = tails.getValue(key).copy(localSourceKey = pending.candidate.agyRevision)
        outgoing[key] = original.copy(
            messageNodes = listOf(updated.copy(selectIndex = messages.indexOfFirst { it.id == reply.id })),
            cliSession = pending.candidate, replyAnchorIds = anchorIds,
        )
        if (owner != null) hiddenUpdates[anchor] = updated
        return original.copy(
            messageNodes = original.messageNodes.map { if (it.id == old.id) updated else it },
            replyAnchorIds = anchorIds,
        )
    }

    suspend fun applyPlan(plan: ReplyPlan, prepared: Conversation, checkpoint: Boolean): Conversation {
        val point = plan.point
        sourceKey = plan.sourceKey
        val read = this.plan(point, plan.operation, checkpointed = plan.regenerate, attempts = plan.attempts)
        if (read.stamp != plan.stamp || read.regenerate != plan.regenerate || read.targetKey != plan.targetKey) replyConflict()
        if (!plan.regenerate) {
            val target = read.target.messageNodes
            if (target.size != plan.target.messageNodes.size || target.size != prepared.messageNodes.size) replyConflict()
            val nodes = target.mapIndexed { index, stored ->
                val expected = plan.target.messageNodes[index]
                val change = prepared.messageNodes[index]
                if (stored.copy(isFavorite = expected.isFavorite) != expected || change.id != stored.id ||
                    change.currentMessage.id != stored.currentMessage.id ||
                    change.messages.map { it.id } != stored.messages.map { it.id }
                ) replyConflict()
                change.copy(isFavorite = stored.isFavorite)
            }
            return prepared.copy(messageNodes = nodes, replyAnchorIds = anchorIds).limitHistoryBy(read.target.cliSession)
        }
        val nodes = original.messageNodes.toMutableList()
        val index = nodes.indexOfFirst { it.id == point.anchor }
        val old = nodes[index]
        val proposed = prepared.getMessageNodeByMessageId(plan.attempts.last()) ?: replyConflict()
        val attempts = plan.attempts.toSet()
        if (plan.attempts.first() != point.to || point.from in attempts || attempts.size != plan.attempts.size) replyConflict()
        val answers = plan.attempts.map { attempt ->
            val answer = proposed.messages.singleOrNull { it.id == attempt } ?: replyConflict()
            if (answer.role != MessageRole.ASSISTANT || answer.parts.isEmpty() ||
                old.messages.any { it.id == attempt && it.stopped != null && it != answer }
            ) replyConflict()
            answer
        }
        val answer = answers.last()
        if (!checkpoint && proposed.currentMessage.id != answer.id) replyConflict()
        val question = prepared.messageNodes.firstOrNull { it.id == point.questionNode } ?: replyConflict()
        val qi = nodes.indexOfFirst { it.id == point.questionNode }
        val oldQuestion = nodes[qi]
        val replacement = question.messages.singleOrNull { candidate -> oldQuestion.messages.none { it.id == candidate.id } }
        val turn = plan.operation?.let { dao.turn(id, it.toString()) }
        val knownPair = turn?.replacementQuestionId?.let(Uuid::parse)
        if (knownPair != null && replacement != null && replacement.id != knownPair) replyConflict()
        if (turn != null) {
            val updated = turn.copy(
                replacementQuestionId = turn.replacementQuestionId ?: replacement?.id?.toString(),
                replyId = answer.id.toString(),
            )
            if (updated != turn && dao.updateTurn(updated) != 1) replyConflict()
        }
        val paired = knownPair ?: replacement?.id ?: question.currentMessage.id
        val versions = old.messages.toMutableList()
        for (attempt in answers) {
            val position = versions.indexOfFirst { it.id == attempt.id }
            if (position < 0) versions.add(attempt) else versions[position] = attempt
            registerAnswer(old, point.copy(to = attempt.id), paired)
        }
        nodes[index] = old.copy(
            messages = versions, storedExtensions = old.storedExtensions + proposed.storedExtensions.filterKeys { it in attempts },
        )
        val questions = if (replacement == null) oldQuestion.messages else oldQuestion.messages + replacement
        nodes[qi] = oldQuestion.copy(messages = questions, storedExtensions = oldQuestion.storedExtensions + question.storedExtensions)
        visible = original.copy(messageNodes = nodes, replyAnchorIds = anchorIds)
        if (!checkpoint) {
            select(point.anchor, answer.id)
            val selected = visible.messageNodes.toMutableList()
            val replacementIndex = questions.indexOfFirst { it.id == paired }
            if (replacementIndex < 0) replyConflict()
            selected[qi] = nodes[qi].copy(selectIndex = replacementIndex)
            val priorIds = nodes.mapTo(hashSetOf()) { it.id }
            val submitted = prepared.messageNodes.associateBy { it.id }
            for (i in 0 until index) {
                if (i == qi) continue
                val change = submitted[selected[i].id] ?: continue
                if (change.currentMessage.id != selected[i].currentMessage.id ||
                    change.messages.map { it.id } != selected[i].messages.map { it.id }
                ) replyConflict()
                selected[i] = change.copy(isFavorite = selected[i].isFavorite)
            }
            val newNodes = prepared.messageNodes.filter { it.id != proposed.id && it.id !in priorIds }
            visible = visible.copy(messageNodes = selected + newNodes)
        }
        if (checkpoint) {
            var cli = original.cliSession
            val pending = cli?.agyPendingTurn
            if (cli != null && pending != null && answer.stopped != null) {
                val attempt = JsonInstant.decodeFromString<AgyPendingTurn>(pending)
                if (attempt.reply == answer.id) {
                    val stopped = JsonInstant.encodeToString(attempt.copy(stoppedByUser = true))
                    cli = cli.copy(agyPendingTurn = null, agyUnsettled = cli.agyUnsettled + stopped)
                }
            }
            return original.copy(messageNodes = visible.messageNodes, replyAnchorIds = anchorIds, cliSession = cli)
        }
        val published = prepared.copy(messageNodes = visible.messageNodes, replyAnchorIds = anchorIds)
        val cli = published.cliSession ?: return published
        val owners = cli.agyQuestionByAnswer + (point.anchor.toString() to point.questionNode.toString())
        return published.copy(cliSession = cli.copy(agyQuestionByAnswer = owners)).withAgyHistoryLinks(original)
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    private data class Links(
        val owners: Map<String, String>,
        val groups: Map<String, List<String>>,
        val copies: Map<String, String>,
        val carried: Set<String>,
        val partial: Set<String>,
        val omitted: Set<String>,
        val agyBindingStatus: String? = null,
        val agyFirstNode: String? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val agyFragmentCopies: Map<String, String> = emptyMap(),
    ) {
        fun restore(cli: ConversationCliSession?) = cli?.copy(
            agyQuestionByAnswer = owners, agyCarriedByQuestion = groups, agyHistoryCopies = copies,
            agyCarried = carried, agyPartlyCarried = partial, agyOmitted = omitted,
            agyBindingStatus = agyBindingStatus, agyFirstNode = agyFirstNode,
            agyFragmentCopies = agyFragmentCopies,
        )
    }

    private suspend fun Conversation.restoreContext(before: Conversation, target: ReplyTailEntity): Conversation {
        val restored = dao.readContext(this@ReplyPaths.id, target.tailId, "history", target.anchorNodeId)
            ?.let { JsonInstant.decodeFromString<Links>(it).restore(before.cliSession) }
        dao.readContext(this@ReplyPaths.id, target.tailId, "policy", target.anchorNodeId)?.let(changedPolicies::add)
        // A never-selected checkpoint has no saved context. It did not inherit the old answer's delivery.
        val host = target.pairedQuestionNodeId
        val cli = cliSession
        val path = if (restored == null && host != null && cli != null && host in cli.agyFragmentCopies) {
            copy(cliSession = cli.copy(agyFragmentCopies = cli.agyFragmentCopies - host))
        } else this
        return path.withAgyHistoryLinks(before, restored).limitHistoryBy(before.cliSession).limitHistoryBy(restored)
    }

    // A missing boundary permits no history. Neither an older branch nor an imported copy can widen it.
    private fun Conversation.limitHistoryBy(limit: ConversationCliSession?): Conversation {
        val cli = cliSession ?: return this
        if (cli.agentId != CliAgent.AGY || limit?.hasRestrictedAgyHistory != true) return this
        fun start(first: String?) = messageNodes.indexOfFirst { it.id.toString() == first }
            .takeIf { it >= 0 } ?: messageNodes.size
        if (cli.hasRestrictedAgyHistory && start(cli.agyFirstNode) >= start(limit.agyFirstNode)) return this
        return copy(cliSession = cli.copy(
            agyBindingStatus = if (cli.agyBindingStatus == "NEEDS_CHOICE") "NEEDS_CHOICE" else limit.agyBindingStatus,
            agyFirstNode = limit.agyFirstNode.orEmpty(),
        ))
    }

    private fun Conversation.requireHistoryChoice(): Conversation {
        val cli = cliSession?.takeIf { it.agentId == CliAgent.AGY } ?: return this
        return copy(cliSession = cli.detachedForWorkspaceChange().copy(
            agyUnsettled = cli.pendingTurns(), agyBindingStatus = "NEEDS_CHOICE",
            agyFirstNode = if (cli.hasRestrictedAgyHistory) cli.agyFirstNode.orEmpty() else null,
        ))
    }

    private suspend fun storeContext(tail: ReplyTailEntity, path: Conversation) {
        val cli = path.cliSession
        val links = if (cli == null) null else {
            val nodes = path.messageNodes.mapTo(hashSetOf()) { it.id.toString() }
            tail.pairedQuestionNodeId?.let(nodes::add)
            val versions = path.messageNodes.flatMapTo(hashSetOf()) { node -> node.messages.map { it.id.toString() } }
            tail.pairedQuestionId?.let(versions::add)
            val owners = cli.agyQuestionByAnswer.filterKeys { it in nodes }.toMutableMap()
            tail.pairedQuestionNodeId?.let { owners.putIfAbsent(tail.anchorNodeId, it) }
            Links(
                owners, cli.agyCarriedByQuestion.filterKeys { it in nodes },
                cli.agyHistoryCopies.filterKeys { it in nodes }, cli.agyCarried.intersect(versions),
                cli.agyPartlyCarried.intersect(versions), cli.agyOmitted.intersect(versions),
                cli.agyBindingStatus.takeIf { cli.hasRestrictedAgyHistory },
                cli.agyFirstNode.takeIf { cli.hasRestrictedAgyHistory },
                cli.agyFragmentCopies.filterKeys { it in nodes },
            )
        }
        val history = links?.let { JsonInstant.encodeToString(it) }
        for ((kind, value) in listOf("history" to history, "policy" to ContextJournal.replyPolicy(path))) {
            if (value == null) dao.deleteContext(id, tail.tailId, kind, tail.anchorNodeId)
            else dao.putContext(id, tail.tailId, kind, tail.anchorNodeId, value)
        }
    }

    @Serializable
    internal data class Removed(
        val node: Uuid,
        val before: Uuid,
        val after: Uuid?,
        val previous: Uuid?,
        val previousVersion: Uuid?,
        val next: Uuid?,
        val owner: String?,
        val positions: Map<Uuid, Int>,
        val choices: Map<String, String>,
        val favorite: FavoriteEntity?,
        val versions: UndoVersions? = null,
    )

    @Serializable
    internal data class UndoVersions(
        val order: List<Uuid>,
        val selected: Uuid,
        val epoch: Long,
        val path: String,
    )

    @Serializable
    internal data class References(
        val affected: Set<Uuid>,
        val assistant: Uuid,
        val epoch: Long,
        val removed: List<Removed>,
        val pairs: Map<String, Pair<String, String>>,
        val subagentLogs: Set<String>,
        val codemodeLogs: Set<String>,
        val afterPath: String? = null,
    )

    private val hiddenUpdates = mutableMapOf<String, MessageNode>()

    fun deletionImpact(messageId: Uuid): DeletionImpact? {
        val node = original.getMessageNodeByMessageId(messageId) ?: return null
        if (node.messages.size == 1) return null
        val anchor = node.id.toString()
        val key = choices[anchor to messageId.toString()] ?: return null
        if (node.messages.any { it.id != messageId && choices[anchor to it.id.toString()] == key }) return null
        val active = if (choice(node) == key) {
            original.messageNodes.drop(original.messageNodes.indexOf(node) + 1).map { it.id.toString() }
        } else emptyList()
        return impactOf(subtree(key, active))
    }

    // The visible suffix acquires its membership only when select() parks it.
    private fun subtree(tailId: String, active: List<String> = emptyList()): Map<String, List<String>> {
        val children = tails.values.groupBy { it.anchorNodeId }
        val result = linkedMapOf<String, List<String>>()
        val pending = ArrayDeque(listOf(tailId))
        while (pending.isNotEmpty()) {
            val key = pending.removeFirst()
            if (key in result) replyConflict()
            val tail = tails.getValue(key)
            if (tail.undoToken != null) continue
            val nodes = if (key == tailId && tail.parkedCount == null) active else members[key].orEmpty().map { it.nodeId }
            result[key] = nodes
            for (node in nodes) children[node].orEmpty().mapTo(pending) { it.tailId }
        }
        return result
    }

    private fun impactOf(branch: Map<String, List<String>>): DeletionImpact? {
        val count = branch.values.sumOf { it.size }
        if (count == 0) return null
        val stamp = CliPrompts.hash(buildString {
            append("$id/${original.assistantId}/${original.generation}/${original.replyEpoch}")
            for ((key, nodes) in branch.toSortedMap()) {
                val tail = previous.getValue(key)
                append(";${tail.anchorNodeId}/${tail.lastAnswerId}/$key")
                for (node in nodes) append('/').append(node)
            }
        })
        return DeletionImpact(count, stamp)
    }

    private val quarantined = mutableMapOf<String, List<String>>()

    private fun quarantine(tailId: String, deletion: Deletion) {
        val branch = subtree(tailId)
        for (key in branch.keys) {
            tails[key] = tails.getValue(key).copy(undoToken = deletion.token.toString(), expiresAt = deletion.expires)
        }
        if (branch.values.any { it.isNotEmpty() }) quarantined.putAll(branch)
    }

    private suspend fun deletionRecord(
        deletion: Deletion, prepared: Conversation,
    ): Pair<OperationReceiptEntity, References> {
        val after = prepared.messageNodes.associateBy { it.id }
        val nodes = original.messageNodes
        val removed = mutableListOf<Removed>()
        val subagent = hashSetOf<String>()
        val codemode = hashSetOf<String>()
        var owner: String? = null
        for ((index, node) in nodes.withIndex()) {
            val changed = after[node.id]
            val gone = node.messages.filter { message -> changed?.messages?.none { it.id == message.id } != false }
            if (gone.isNotEmpty()) {
                if (gone.any { it.id !in deletion.affected }) replyConflict()
                if (gone.any { it.getTools().isNotEmpty() }) {
                    subagent += extractSubagentLogNamesFromMessages(JsonInstant.encodeToString(gone))
                    codemode += CodemodeRunLogStore.extractFileNamesFromMessages(gone)
                }
                val key = NodeFavoriteAdapter.buildRefKey(id, node.id.toString())
                removed += Removed(
                    node.id, node.currentMessage.id, changed?.currentMessage?.id,
                    nodes.getOrNull(index - 1)?.id, nodes.getOrNull(index - 1)?.currentMessage?.id,
                    nodes.getOrNull(index + 1)?.id, owner,
                    gone.associate { it.id to node.messages.indexOf(it) },
                    gone.mapNotNull { message ->
                        val version = message.id.toString()
                        choices[node.id.toString() to version]?.let { version to it }
                    }.toMap(),
                    if (changed == null) db.favoriteDao().getByRefKey(key) else null,
                )
            }
            owner = choice(node) ?: owner
        }
        val pairs = tails.values.mapNotNull { tail ->
            val question = tail.pairedQuestionId ?: return@mapNotNull null
            val node = tail.pairedQuestionNodeId ?: return@mapNotNull null
            if (Uuid.parse(question) in deletion.affected) tail.tailId to (node to question) else null
        }.toMap()
        val refs = References(deletion.affected, original.assistantId, original.replyEpoch + 1, removed, pairs, subagent, codemode)
        val now = System.currentTimeMillis()
        val key = "message-delete:$id:${deletion.token}"
        val receipt = OperationReceiptEntity(
            operationId = key, domain = "MESSAGE_DELETE", objectKey = "conversation:$id", phase = "APPLIED",
            beforeToken = deletion.digest, afterToken = "${deletion.generation}:${deletion.expires}", createdAt = now, updatedAt = now,
        )
        val receipts = db.operationReceiptDao()
        if (now > deletion.expires || original.generation != deletion.generation || receipts.get(key) != null) replyConflict()
        return receipt to refs
    }

    private val linkedUndos = mutableMapOf<OperationReceiptEntity, References>()

    private suspend fun undoDeletion(undo: Deletion, prepared: Conversation): Conversation {
        val key = "message-delete:$id:${undo.token}"
        val receipts = db.operationReceiptDao()
        val receipt = receipts.get(key) ?: replyConflict()
        val saved = receipts.get("$key:refs") ?: replyConflict()
        val refs = JsonInstant.decodeFromString<References>(saved.afterToken)
        val now = System.currentTimeMillis()
        if (receipt.domain != "MESSAGE_DELETE" || receipt.objectKey != "conversation:$id" ||
            receipt.beforeToken != undo.digest || receipt.afterToken != "${undo.generation}:${undo.expires}" ||
            original.generation != undo.generation || original.assistantId != refs.assistant ||
            now > undo.expires || receipts.advanceReceipt(key, "APPLIED", receipt.afterToken, "ROLLED_BACK", receipt.afterToken, now) != 1
        ) replyConflict()
        receipts.delete(saved.operationId)
        // A later deletion records positions in the already shortened list. Reinsert outstanding
        // removals in reverse order, then share that ordering with the remaining undo tokens.
        val pending = receipts.listByObject("conversation:$id")
        val open = pending.filter { it.domain == "MESSAGE_DELETE" && it.phase == "APPLIED" &&
            it.afterToken.substringBefore(':') == undo.generation.toString() &&
            (it.afterToken.substringAfter(':').toLongOrNull() ?: 0) >= now
        }.mapTo(hashSetOf()) { "${it.operationId}:refs" }
        val siblings = pending.filter { it.domain == "MESSAGE_DELETE_REFERENCES" && it.operationId in open }
            .associateWith { JsonInstant.decodeFromString<References>(it.afterToken) }
            .filterValues { it.assistant == refs.assistant }

        fun versionState(row: Removed, live: MessageNode?): UndoVersions? {
            val others = siblings.mapNotNull { (receipt, peer) ->
                val removed = peer.removed.singleOrNull { it.node == row.node } ?: return@mapNotNull null
                receipt to (peer.epoch to removed)
            }
            if (others.isEmpty() && row.versions == null) return null
            val records = (others.map { it.second } + (refs.epoch to row)).sortedByDescending { it.first }
            val previous = records.mapNotNull { it.second.versions }.maxByOrNull { it.epoch }
            val order = live?.messages?.map { it.id }.orEmpty().toMutableList()
            for ((epoch, removed) in records) {
                if (previous != null && epoch <= previous.epoch) break
                for ((version, index) in removed.positions.entries.sortedBy { it.value }) {
                    if (version !in order) order.add(index.coerceAtMost(order.size), version)
                }
            }
            val ids = order.toMutableSet()
            for ((_, removed) in records) ids += removed.positions.keys
            val full = (previous?.order.orEmpty().filter { it in ids } + order).distinct()
            var selected = live?.currentMessage?.id
            val latest = (siblings.values + refs).firstOrNull { it.epoch == original.replyEpoch }
            var expected = if (latest?.afterPath != null && latest.afterPath != original.replyPathStamp) -1L else original.replyEpoch
            for ((epoch, removed) in records) {
                if (previous != null && epoch <= previous.epoch) break
                if (epoch != expected || removed.after != selected) break
                selected = removed.before
                expected--
            }
            if (previous?.epoch == expected && previous.path == original.replyPathStamp) selected = previous.selected
            val state = UndoVersions(full, selected ?: row.before, original.replyEpoch + 1, "")
            for ((receipt, _) in others) {
                val peer = linkedUndos[receipt] ?: siblings.getValue(receipt)
                linkedUndos[receipt] = peer.copy(removed = peer.removed.map {
                    if (it.node == row.node) it.copy(versions = state) else it
                })
            }
            return state
        }
        fun ordered(versions: List<UIMessage>, state: UndoVersions?): List<UIMessage> {
            if (state == null) return versions
            val ranks = state.order.withIndex().associate { it.value to it.index }
            return versions.sortedBy { ranks[it.id] ?: Int.MAX_VALUE }
        }

        tails.replaceAll { _, tail ->
            if (tail.undoToken != undo.token.toString()) tail else tail.copy(undoToken = null, expiresAt = null)
        }

        for ((tailId, pair) in refs.pairs) {
            val tail = tails[tailId] ?: continue
            if (tail.pairedQuestionNodeId == null) {
                tails[tailId] = tail.copy(pairedQuestionNodeId = pair.first, pairedQuestionId = pair.second)
            }
        }
        val nodes = prepared.messageNodes.toMutableList()
        var reopened: ReplyTailEntity? = null
        for (row in refs.removed) {
            val index = nodes.indexOfFirst { it.id == row.node }
            val inserted = nodes.getOrNull(index) ?: replyConflict()
            val anchor = row.node.toString()
            val live = original.messageNodes.firstOrNull { it.id == row.node }
            for ((version, tail) in row.choices) {
                val returned = tails[tail] ?: replyConflict()
                if (returned.anchorNodeId != anchor || returned.undoToken != null) replyConflict()
                // Another undo may already have brought the anchor back on a different path.
                if (previous[tail]?.undoToken == undo.token.toString() && returned.parkedCount == null &&
                    (live != null || anchor in owners)
                ) {
                    if (row.next != null) replyConflict()
                    tails[tail] = returned.copy(parkedCount = 0)
                }
                choices[anchor to version] = tail
            }
            val owner = if (live != null) null else {
                owners[anchor] ?: row.owner?.takeIf { tails[it]?.parkedCount != null }
                    ?: row.next?.let { owners[it.toString()] }?.takeUnless { tails[it]?.anchorNodeId == anchor }
                    ?: row.previous?.let { previous ->
                        owners[previous.toString()] ?: choices[previous.toString() to row.previousVersion.toString()]
                            ?.takeIf { tails[it]?.parkedCount != null }
                    }
            }
            if (owner != null) {
                val parent = tails.getValue(owner)
                if (parent.undoToken != null) replyConflict()
                val parked = members[owner].orEmpty().toMutableList()
                val existing = parked.indexOfFirst { it.nodeId == anchor }
                if (existing >= 0) {
                    val entity = dao.getOriginalNodeById(id, anchor) ?: replyConflict()
                    val old = decodeNodeOrSkip(entity, emptySet()) { replyConflict() } ?: replyConflict()
                    val versions = old.messages.toMutableList()
                    for (message in inserted.messages) {
                        val position = row.positions[message.id] ?: continue
                        if (versions.none { it.id == message.id }) versions.add(position.coerceAtMost(versions.size), message)
                    }
                    val sorted = ordered(versions, versionState(row, old))
                    hiddenUpdates[anchor] = old.copy(
                        messages = sorted, selectIndex = sorted.indexOfFirst { it.id == old.currentMessage.id },
                        storedExtensions = old.storedExtensions + inserted.storedExtensions,
                    )
                } else {
                    val next = parked.indexOfFirst { it.nodeId == row.next?.toString() }
                    val prev = parked.indexOfFirst { it.nodeId == row.previous?.toString() }
                    val position = when {
                        next >= 0 -> next
                        prev >= 0 -> prev + 1
                        parent.anchorNodeId == row.previous?.toString() -> 0
                        else -> replyConflict()
                    }
                    parked.add(position, ReplyTailNodeEntity(id, anchor, owner, position))
                    members[owner] = parked.mapIndexed { i, item -> item.copy(ordinal = i) }
                    tails[owner] = parent.copy(parkedCount = parked.size)
                    val sorted = ordered(inserted.messages, versionState(row, null))
                    hiddenUpdates[anchor] = inserted.copy(messages = sorted,
                        selectIndex = sorted.indexOfFirst { it.id == inserted.currentMessage.id })
                }
                nodes.removeAt(index)
            } else if (live != null) {
                val state = versionState(row, live)
                val versions = ordered(inserted.messages, state)
                val selected = when {
                    state != null -> state.selected.takeIf { id -> versions.any { it.id == id } } ?: live.currentMessage.id
                    original.replyEpoch == refs.epoch && live.currentMessage.id == row.after &&
                        (refs.afterPath == null || refs.afterPath == original.replyPathStamp) -> row.before
                    else -> live.currentMessage.id
                }
                val position = versions.indexOfFirst { it.id == selected }
                if (position < 0) replyConflict()
                nodes[index] = inserted.copy(messages = versions, selectIndex = position)
            } else {
                val state = versionState(row, null)
                val versions = ordered(inserted.messages, state)
                val selected = versions.indexOfFirst { it.id == state?.selected }.takeIf { it >= 0 }
                    ?: versions.indexOfFirst { it.id == inserted.currentMessage.id }
                val restored = inserted.copy(messages = versions, selectIndex = selected)
                nodes[index] = restored
                val returned = choice(restored)?.let { tails.getValue(it) }
                if (returned?.parkedCount != null) {
                    // The later deletion removed the last version. Do not graft unrelated appends onto this branch.
                    if (reopened != null || index != nodes.lastIndex || row.previous != nodes.getOrNull(index - 1)?.id ||
                        returned.pairedQuestionNodeId != null && nodes.none {
                            it.id.toString() == returned.pairedQuestionNodeId && it.currentMessage.id.toString() == returned.pairedQuestionId
                        }
                    ) replyConflict()
                    nodes.addAll(readTail(returned))
                    members.remove(returned.tailId)
                    tails[returned.tailId] = returned.copy(parkedCount = null, lastAnswerId = restored.currentMessage.id.toString())
                    reopened = returned
                }
            }
            row.favorite?.let { favorite ->
                if (!db.favoriteDao().existsByRefKey(favorite.refKey)) db.favoriteDao().upsert(favorite)
            }
        }
        if (hiddenUpdates.isNotEmpty() && refs.removed.all { it.node.toString() in hiddenUpdates }) return original
        val restored = prepared.copy(messageNodes = nodes, replyAnchorIds = anchorIds)
        return if (reopened == null) restored else restored.restoreContext(original, reopened).requireHistoryChoice()
    }

    suspend fun edit(
        prepared: Conversation,
        deletion: Deletion?,
        undo: Deletion?,
        removed: Set<Uuid>,
        allowSelection: Boolean,
        expectedDeletionImpact: String?,
        editedFrom: Uuid?,
    ): Conversation {
        var record: Pair<OperationReceiptEntity, References>? = null
        val result = when {
            undo != null -> undoDeletion(undo, prepared)
            deletion != null -> {
                val old = original.messageNodes.associateBy { it.id }
                val normalized = prepared.copy(messageNodes = prepared.messageNodes.map { node ->
                    val previous = old[node.id] ?: return@map node
                    if (previous.messages.size <= node.messages.size) return@map node
                    val selected = node.messages.indexOfFirst { it.id == previous.currentMessage.id }
                    if (selected < 0 || selected == node.selectIndex) node else node.copy(selectIndex = selected)
                })
                record = deletionRecord(deletion, normalized)
                normalized
            }
            else -> prepared
        }
        val edited = result.messageNodes.associateBy { it.id }
        if (edited.size != result.messageNodes.size) replyConflict()
        if (editedFrom != null) {
            val source = original.getMessageNodeByMessageId(editedFrom) ?: replyConflict()
            if (source.id in original.replyAnchorIds) {
                val changed = edited[source.id] ?: replyConflict()
                val versions = source.messages.mapTo(hashSetOf()) { it.id }
                val added = changed.messages.singleOrNull { it.id !in versions } ?: replyConflict()
                if (changed.currentMessage.id != added.id || changed.messages.size != versions.size + 1) replyConflict()
                val anchor = source.id.toString()
                choices[anchor to added.id.toString()] = choices[anchor to editedFrom.toString()] ?: replyConflict()
            }
        }
        val allowed = deletion?.affected ?: undo?.affected ?: removed
        if (undo == null && allowed.isNotEmpty()) {
            tails.replaceAll { _, tail ->
                val question = tail.pairedQuestionId
                if (question != null && Uuid.parse(question) in allowed &&
                    edited[tail.pairedQuestionNodeId?.let(Uuid::parse)]?.messages.orEmpty().none { it.id.toString() == question }
                ) tail.copy(pairedQuestionNodeId = null, pairedQuestionId = null) else tail
            }
        }
        var switchedAt: Uuid? = null
        for (node in original.messageNodes) {
            val anchor = node.id.toString()
            val next = edited[node.id]
            val tailId = choice(node)
            if (next == null) {
                if (node.messages.any { it.id !in allowed }) replyConflict()
                if (tailId == null) continue
                for (message in node.messages) choices.remove(anchor to message.id.toString())
                for (tail in tails.values.filter { it.anchorNodeId == anchor && it.undoToken == null }) {
                    if (deletion != null) quarantine(tail.tailId, deletion)
                    else if (members[tail.tailId].isNullOrEmpty()) tails.remove(tail.tailId) else replyConflict()
                }
                continue
            }
            if (node === next || node == next) continue
            val versions = next.messages.mapTo(hashSetOf()) { it.id.toString() }
            if (versions.size != next.messages.size || node.messages.any { it.id.toString() !in versions && it.id !in allowed }) {
                replyConflict()
            }
            if (tailId == null) continue
            for (version in versions) choices.putIfAbsent(anchor to version, tailId)
            if (next.currentMessage.id != node.currentMessage.id) {
                val ids = node.messages.mapTo(hashSetOf()) { it.id }
                val extra = next.messages.filterNot { it.id in ids }
                if (extra.isNotEmpty()) {
                    visible = visible.copy(messageNodes = visible.messageNodes.map {
                        if (it.id != node.id) it else node.copy(messages = node.messages + extra)
                    })
                }
                if (choice(next) != tailId) {
                    if (!allowSelection && deletion == null && undo == null) replyConflict()
                    switchedAt = node.id
                }
                select(node.id, next.currentMessage.id)
            }
            for (message in node.messages) {
                val version = message.id.toString()
                if (version in versions) continue
                val key = choices.remove(anchor to version) ?: replyConflict()
                val tail = tails.getValue(key)
                val alias = versions.firstOrNull { choices[anchor to it] == key }
                if (alias != null) {
                    if (tail.lastAnswerId == version) tails[key] = tail.copy(lastAnswerId = alias)
                } else if (deletion != null) quarantine(key, deletion)
                else if (members[key].isNullOrEmpty()) tails.remove(key) else replyConflict()
            }
        }
        if (impactOf(quarantined)?.stamp != expectedDeletionImpact) replyConflict()
        val active = if (switchedAt == null) result else {
            val pivot = visible.messageNodes.indexOfFirst { it.id == switchedAt }
            val prefix = visible.messageNodes.take(pivot + 1).mapNotNull { node ->
                val change = edited[node.id] ?: return@mapNotNull null
                if (node.id != switchedAt && change.currentMessage.id != node.currentMessage.id &&
                    original.messageNodes.firstOrNull { it.id == node.id }?.currentMessage?.id == change.currentMessage.id
                ) node else change
            }
            // A native projection prepared before the edit described the outgoing continuation.
            result.copy(messageNodes = prefix + visible.messageNodes.drop(pivot + 1))
                .withAgyHistoryLinks(original, visible.cliSession).limitHistoryBy(visible.cliSession).requireHistoryChoice()
        }
        val anchors = tails.values.filter { it.undoToken == null }.groupBy { it.anchorNodeId }
        val live = active.messageNodes.associateBy { it.id.toString() }
        val parked = parkedIds
        for ((anchor, alternatives) in anchors) {
            val selected = alternatives.singleOrNull { it.parkedCount == null } ?: replyConflict()
            if (choices[anchor to selected.lastAnswerId] != selected.tailId) replyConflict()
            val node = live[anchor] ?: hiddenUpdates[anchor]
            if (node != null) validateAnchor(node, alternatives)
            else if (anchor !in parked) replyConflict()
        }
        record?.let { (receipt, refs) ->
            val receipts = db.operationReceiptDao()
            receipts.insert(receipt)
            receipts.insert(receipt.copy(operationId = "${receipt.operationId}:refs", domain = "MESSAGE_DELETE_REFERENCES",
                afterToken = JsonInstant.encodeToString(refs.copy(afterPath = active.replyPathStamp))))
        }
        for ((receipt, refs) in linkedUndos) {
            val updated = refs.copy(removed = refs.removed.map { row ->
                val state = row.versions
                if (state?.epoch == original.replyEpoch + 1) row.copy(versions = state.copy(path = active.replyPathStamp)) else row
            })
            if (db.operationReceiptDao().advanceReceipt(receipt.operationId, receipt.phase, receipt.afterToken,
                    receipt.phase, JsonInstant.encodeToString(updated), System.currentTimeMillis()) != 1
            ) replyConflict()
        }
        return active.copy(replyAnchorIds = anchorIds)
    }

    suspend fun save(encode: (MessageNode) -> String) {
        val moved = (oldMembers.keys + members.keys).filter { oldMembers[it] != members[it] }.toMutableSet()
        for (node in hiddenUpdates.keys) owners[node]?.let(moved::add)
        for (key in moved) {
            val expected = oldMembers[key].orEmpty().size
            if (dao.deleteMembers(id, key) != expected) replyConflict()
        }
        for ((key, tail) in tails) if (tail != previous[key]) dao.upsertTail(tail)
        for ((key, path) in outgoing) tails[key]?.let { storeContext(it, path) }
        for ((anchor, version) in oldChoices.keys - choices.keys) {
            if (dao.deleteChoice(id, anchor, version) != 1) replyConflict()
        }
        val changed = choices.mapNotNull { (key, owner) ->
            if (owner == oldChoices[key]) null else ReplyChoiceEntity(id, key.first, key.second, owner)
        }
        if (changed.isNotEmpty()) dao.upsertChoices(changed)
        for (key in previous.keys - tails.keys) if (dao.deleteTail(id, key) != 1) replyConflict()
        for ((nodeId, node) in hiddenUpdates) {
            val prior = if (nodeId in owners) dao.getOriginalNodeById(id, nodeId) ?: replyConflict() else null
            val row = MessageNodeEntity(nodeId, id, prior?.nodeIndex ?: 0, encode(node), node.selectIndex)
            if (prior != null) {
                if (dao.updateActiveNode(id, nodeId, row.nodeIndex, row.messages, row.selectIndex) != 1) replyConflict()
            } else dao.insertNodes(listOf(row))
        }
        for (key in moved) {
            val rows = members[key].orEmpty()
            if (rows.isNotEmpty()) dao.insertMembers(rows)
        }
    }
}

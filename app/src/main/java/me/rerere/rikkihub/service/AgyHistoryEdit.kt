package me.rerere.rikkihub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ContextCheckpointKind
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.displayTextOf
import me.rerere.ai.ui.limitContext
import me.rerere.rikkihub.data.ai.COLLABORATION_GRANT
import me.rerere.rikkihub.data.ai.tools.TOOL_REVIEW
import me.rerere.rikkihub.data.ai.tools.issuedWorkspaceIdentity
import me.rerere.rikkihub.data.ai.tools.matchesApprovalTarget
import me.rerere.rikkihub.data.ai.tools.review
import me.rerere.rikkihub.data.board.CompanionRevision
import me.rerere.rikkihub.data.board.hasCompleteAgyReply
import me.rerere.rikkihub.data.ai.transformers.withoutMessageRecord
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Entry
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.MediaSlot
import me.rerere.rikkihub.data.cli.AgyPendingTurn
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliInput
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.hasVisibleAgyText
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.projects.withoutProjectHistory
import me.rerere.rikkihub.ui.hooks.DraftInsertion
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.uuid.Uuid
import java.io.File
import java.security.MessageDigest
import java.util.WeakHashMap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkihub.data.workspace.WORKSPACE_PATH_METADATA_KEY
import me.rerere.rikkihub.data.workspace.workspacePath

internal class MissingAgyFile(val index: Int, val name: String, val mime: String) : IllegalStateException(name)

internal val UIMessagePart.agyFileUrl get() = when (this) {
    is UIMessagePart.Image -> url
    is UIMessagePart.Document -> url
    is UIMessagePart.Audio -> url
    is UIMessagePart.Video -> url
    else -> null
}

internal val UIMessagePart.agyFileDigest get() = (metadata?.get("rk_agy_content") as? JsonPrimitive)?.content

internal fun File.attachmentDigest(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().buffered().use { stream ->
        val bytes = ByteArray(65536)
        while (true) {
            val size = stream.read(bytes)
            if (size < 0) break
            digest.update(bytes, 0, size)
        }
    }
    return digest.digest().toHexString()
}

internal fun UIMessagePart.identifiedFile(digest: String?, replacement: String? = null): UIMessagePart {
    val info = metadata.orEmpty().toMutableMap()
    if (replacement != null) {
        info.remove(WORKSPACE_PATH_METADATA_KEY)
        info.remove("fileId")
    }
    if (digest == null) info.remove("rk_agy_content") else info["rk_agy_content"] = JsonPrimitive(digest)
    val data = info.takeIf { it.isNotEmpty() }?.let(::JsonObject)
    return when (this) {
        is UIMessagePart.Image -> copy(url = replacement ?: url, metadata = data)
        is UIMessagePart.Document -> copy(url = replacement ?: url, metadata = data)
        is UIMessagePart.Audio -> copy(url = replacement ?: url, metadata = data)
        is UIMessagePart.Video -> copy(url = replacement ?: url, metadata = data)
        else -> this
    }
}

private fun UIMessagePart.sameAgyPart(other: UIMessagePart): Boolean {
    if (this == other) return true
    if (agyFileDigest == null || agyFileDigest != other.agyFileDigest || workspacePath != other.workspacePath) return false
    return when {
        this is UIMessagePart.Image && other is UIMessagePart.Image -> originalDetail == other.originalDetail
        this is UIMessagePart.Document && other is UIMessagePart.Document -> fileName == other.fileName && mime == other.mime
        this is UIMessagePart.Audio && other is UIMessagePart.Audio -> true
        this is UIMessagePart.Video && other is UIMessagePart.Video -> true
        else -> false
    }
}

internal fun List<UIMessagePart>.sameAgyParts(other: List<UIMessagePart>): Boolean =
    size == other.size && indices.all { this[it].sameAgyPart(other[it]) }

private fun UIMessage.sameAgyBody(other: UIMessage): Boolean = this === other ||
    role == other.role && parts.sameAgyParts(other.parts) && stopReason == other.stopReason &&
        stopped == other.stopped &&
        cliHistoryStatus == other.cliHistoryStatus && isContextCheckpoint == other.isContextCheckpoint &&
        checkpointMeta == other.checkpointMeta

private val UIMessage.adoptedSummary: Boolean
    get() = activeCheckpoint && !isClearContextCheckpoint &&
        (cliHistoryStatus == "manual" || checkpointMeta?.kind == ContextCheckpointKind.MANUAL)

internal fun ConversationCliSession.awaitingHistory(message: UIMessage): Boolean =
    message.cliHistoryStatus == "unsent" && message.id.toString() !in agyCarried &&
        message.id.toString() !in agyPartlyCarried && message.id.toString() !in agyOmitted

private fun UIMessage.initialMaterialReceipts(attemptId: String?): Map<Uuid?, List<UIMessage.CliInput>> {
    val initial = cliInput.filter {
        it.call == "initial" && it.messageId != null && it.kind in materialKinds &&
            (it.scope == null || it.scope == "material")
    }
    val attempt = attemptId ?: initial.map { it.attempt }.distinct().singleOrNull() ?: return emptyMap()
    return initial.filter { it.attempt == attempt }.groupBy { it.messageId }
}

private val materialKinds = setOf("text", "document", "image", "reference")

internal fun ConversationCliSession.settleAgyMaterials(
    awaiting: Collection<Uuid>,
    reply: UIMessage,
    attemptId: String?,
): ConversationCliSession {
    if (awaiting.isEmpty()) return this
    val receipts = reply.initialMaterialReceipts(attemptId)
    val full = agyCarried.toMutableSet()
    val partial = agyPartlyCarried.toMutableSet()
    val omitted = agyOmitted.toMutableSet()
    for (messageId in awaiting) {
        val id = messageId.toString()
        val parts = receipts[messageId].orEmpty()
        full.remove(id)
        partial.remove(id)
        omitted.remove(id)
        when {
            parts.isEmpty() -> Unit
            parts.all { it.totalBytes > 0 && it.retainedBytes == 0L } -> omitted += id
            parts.any { it.partial } && parts.any { (it.retainedBytes ?: 0) > 0 } -> partial += id
            parts.all { it.retainedBytes == it.totalBytes && it.kind != "reference" && it.kind != "image" } -> full += id
            // The node remains attached to the original question even when coverage was not measured.
            else -> Unit
        }
    }
    return copy(agyCarried = full, agyPartlyCarried = partial, agyOmitted = omitted)
}

// A saved-only version may still say "unsent" after another version of its node was delivered.
private class AgyHistoryOwnership(chat: Conversation) {
    private val cli = checkNotNull(chat.cliSession)
    private val attempts = cli.pendingTurns()
    private val decoded = attempts.mapNotNull { encoded ->
        runCatching { JsonInstant.decodeFromString<AgyPendingTurn>(encoded) }.getOrNull()
    }
    // A stop in agyUnsettled only locates native evidence. It is no longer awaiting an answer.
    val stoppedTurns = decoded.filter { it.stoppedByUser }
    val pending = decoded.filterNot { it.stoppedByUser }
    private val clipped = mutableMapOf<Uuid, List<UIMessage.CliInput>>()
    // An older attempt can still name the same saved question after a different reply has been accepted.
    private val answered = buildSet {
        if (pending.isEmpty() && cli.agyCarriedByQuestion.isEmpty()) return@buildSet
        val unresolvedReplies = pending.mapTo(hashSetOf()) { it.reply }
        val questions = pending.filterNot { it.workDelivery }.mapTo(hashSetOf()) { it.questionId }
        val nodes = chat.messageNodes.withoutLocalCommands().filterNot { it.currentMessage.isContextCheckpoint }
        val byId = nodes.associateBy { it.id.toString() }
        for ((index, node) in nodes.withIndex()) {
            val answer = node.currentMessage
            if (answer.role != MessageRole.ASSISTANT || answer.isContextCheckpoint || answer.isSynthetic ||
                answer.id in unresolvedReplies || answer.cliHistoryStatus == "uncertain" && answer.stopped == null ||
                answer.cliHistoryStatus == "action"
            ) continue
            val owner = cli.agyQuestionByAnswer[node.id.toString()]
            val question = if (owner != null) byId[owner] else nodes.getOrNull(index - 1)
            if (question == null || question.role != MessageRole.USER || question.currentMessage.isContextCheckpoint) continue
            val id = question.id.toString()
            val group = cli.agyCarriedByQuestion[id].orEmpty()
            if (pending.isNotEmpty() && cli.acpSessionId != null &&
                (question.currentMessage.id in questions || group.isNotEmpty()) &&
                (answer.hasCompleteAgyReply() || stoppedTurns.any { turn ->
                    turn.reply == answer.stopped?.origin && turn.questionId == question.currentMessage.id
                })
            ) add(id)
            if (group.isEmpty()) continue
            val origin = answer.stopped?.origin
            val evidence = if (origin == null || origin == answer.id) answer else {
                node.messages.singleOrNull { it.id == origin && it.stopped?.origin == origin } ?: continue
            }
            if (evidence.cliInput.none { it.partial && it.call == "initial" }) continue
            val receipts = evidence.initialMaterialReceipts(null)
            for (member in group) {
                val version = byId[member]?.currentMessage?.id ?: continue
                val parts = receipts[version] ?: continue
                if (parts.any { it.partial }) clipped[version] = parts
            }
        }
    }
    private val confirmedMaterials = cli.agyCarriedByQuestion.filterKeys { it in answered }.values.flatten().toHashSet()
    private val awaiting = pending.flatMapTo(hashSetOf()) { it.awaiting }
    private val awaitingNodes = buildSet {
        for (turn in pending) {
            if (turn.workDelivery) continue
            val host = chat.getMessageNodeByMessageId(turn.questionId) ?: continue
            addAll(turn.candidate.agyCarriedByQuestion[host.id.toString()].orEmpty())
        }
    }
    private val unresolved = buildSet {
        for (turn in pending) {
            add(turn.reply)
            if (turn.workDelivery) continue
            val question = turn.questionId
            val active = cli.agyPendingTurn != null && turn === decoded.last() &&
                (turn.candidate.acpSessionId == null || turn.candidate.acpSessionId == cli.acpSessionId)
            if (active || chat.getMessageNodeByMessageId(question)?.id?.toString() !in answered) add(question)
        }
    }
    private val deliveredNodes = buildSet {
        addAll(cli.agyCarriedByQuestion.keys)
        cli.agyCarriedByQuestion.values.forEach { addAll(it) }
        addAll(cli.agyQuestionByAnswer.values)
    }

    fun held(node: MessageNode): Boolean {
        val message = node.currentMessage
        if (message.id in unresolved || message.stopped?.origin in unresolved) return true
        val id = node.id.toString()
        return id !in confirmedMaterials && (id in awaitingNodes || node.messages.any { it.id in awaiting })
    }

    fun resolve(node: MessageNode, questionId: Uuid?): MessageNode? {
        val message = node.currentMessage
        if (held(node)) return null
        if (message.id == questionId || message.isContextCheckpoint) return node
        if (message.id.toString() in cli.agyOmitted && message.id !in clipped) return null
        if (message.role != MessageRole.USER || message.cliHistoryStatus != "unsent") return node
        val delivered = node.id.toString() in deliveredNodes || node.messages.any {
            it.id.toString() in cli.agyCarried || it.id.toString() in cli.agyPartlyCarried
        }
        if (!delivered) return node.takeIf { attempts.size == decoded.size }
        return node.copy(messages = node.messages.toMutableList().apply {
            set(node.selectIndex, message.copy(cliHistoryStatus = null))
        })
    }

    // The native input row can contain more than the first model request actually received.
    fun project(node: MessageNode, questionId: Uuid?): MessageNode? {
        val resolved = resolve(node, questionId) ?: return null
        val message = resolved.currentMessage
        if (message.id == questionId) return resolved
        val id = message.id.toString()
        if (id in cli.agyOmitted) return null
        val receipts = clipped[message.id] ?: return resolved.takeUnless { id in cli.agyPartlyCarried }
        val slots = message.sourceSlots
        val retained = mutableListOf<Int?>()
        val references = mutableSetOf<Int>()
        val parts = message.parts.mapIndexedNotNull { index, part ->
            val original = if (slots == null) index else slots.getOrNull(index)
            val item = original?.let { slot -> receipts.singleOrNull { it.part == slot } }
            val bytes = item?.retainedBytes
            val selected = when {
                original == null -> part
                item == null -> part.takeUnless { it is UIMessagePart.Text && it.text.isNotBlank() }
                bytes == null -> part
                bytes == item.totalBytes -> part
                bytes == 0L -> null
                part is UIMessagePart.Text && item.kind == "text" && CliPrompts.hash(part.text) == item.sha256 -> {
                    part.editedAgyText(part.text.take(DraftInsertion.utf8PrefixCharOffset(part.text, bytes)))
                }
                else -> null
            } ?: return@mapIndexedNotNull null
            if (index in message.referenceSlots) references += retained.size
            retained += original
            selected
        }
        if (parts.isEmpty()) return null
        return resolved.copy(messages = resolved.messages.toMutableList().apply {
            set(resolved.selectIndex, message.copy(parts = parts, sourceSlots = retained, referenceSlots = references))
        })
    }
}

internal fun Conversation.withoutPendingHistory(): Conversation {
    val cli = cliSession ?: return this
    val delivery = AgyHistoryOwnership(this)
    val kept = messageNodes.mapNotNull { node ->
        delivery.resolve(node, null)?.takeUnless { cli.awaitingHistory(it.currentMessage) }
    }
    return if (kept == messageNodes) this else copy(messageNodes = kept)
}

internal val ConversationCliSession.hasRestrictedAgyHistory: Boolean
    get() = when (agyBindingStatus) {
        "NOT_INCLUDED", "PARTIAL", "UNKNOWN" -> true
        "NEEDS_CHOICE" -> agyFirstNode != null
        else -> false
    }

private fun Conversation.permittedHistory(): Set<Uuid>? {
    val cli = cliSession ?: return null
    if (!cli.hasRestrictedAgyHistory) return null
    return messageNodes.dropWhile { it.id.toString() != cli.agyFirstNode }.mapTo(hashSetOf()) { it.currentMessage.id }
}

internal fun Conversation.effectiveHistory(policy: ContextPolicy = ContextJournal.policy(id)): List<UIMessage> {
    if (cliSession?.agentId != CliAgent.AGY) return policy.project(this).withoutProjectHistory().activeHistory()
    val selected = AgyHistoryEdit.select(this, policy, null, 0).history
    val permitted = permittedHistory() ?: return selected
    return selected.filter { it.id in permitted }
}

// Undo and tail switches restore relationships, never the old session, grants or pending attempts.
internal fun Conversation.withAgyHistoryLinks(
    previous: Conversation,
    restored: ConversationCliSession? = null,
): Conversation {
    val cli = cliSession ?: return this
    if (cli.agentId != CliAgent.AGY) return this
    val kept = messageNodes.associateBy { it.id.toString() }
    val versions = kept.values.flatMapTo(hashSetOf()) { node -> node.messages.map { it.id.toString() } }
    val before = previous.messageNodes.withoutLocalCommands()
    val oldSelections = previous.messageNodes.associate { it.id.toString() to it.currentMessage.id }
    val incoming = kept.filter { (key, node) -> node.currentMessage.id != oldSelections[key] }.keys.toMutableSet()
    if (restored != null) {
        for (node in messageNodes) {
            val key = node.id.toString()
            if (key !in incoming || node.id !in replyAnchorIds) continue
            val host = restored.agyQuestionByAnswer[key] ?: cli.agyQuestionByAnswer[key]
            if (host != null && host in kept) incoming.add(host)
        }
    }
    val owners = (cli.agyQuestionByAnswer + restored?.agyQuestionByAnswer.orEmpty().filterKeys { it in incoming })
        .filterKeys { it in kept }.toMutableMap()
    var question: String? = null
    for (node in before) {
        val message = node.currentMessage
        if (message.isContextCheckpoint || message.isSynthetic) continue
        if (message.role == MessageRole.USER) {
            question = node.id.toString()
        } else if (message.role == MessageRole.ASSISTANT) {
            val answer = node.id.toString()
            val owner = previous.cliSession?.agyQuestionByAnswer?.get(answer) ?: question
            // Keep a dangling owner on purpose. The preceding surviving question is not the owner.
            if (answer in kept && owner != null && owner !in kept) owners.putIfAbsent(answer, owner)
            question = null
        }
    }
    val restoredGroups = restored?.agyCarriedByQuestion.orEmpty().filter { (host, members) ->
        host in incoming || members.any { it in incoming }
    }
    val reclaimed = restoredGroups.values.flatten().toSet()
    val groups = buildMap {
        for ((host, members) in cli.agyCarriedByQuestion + restoredGroups) {
            if (host in reclaimed) continue
            val group = members.filter { it in kept && (it !in reclaimed || host in restoredGroups) }
            if (host in kept) put(host, group)
            else if (group.isNotEmpty()) put(group.last(), group.dropLast(1))
        }
    }
    val copies = (cli.agyHistoryCopies + restored?.agyHistoryCopies.orEmpty().filterKeys { it in incoming })
        .filterKeys { it in kept }
    val fragments = cli.agyFragmentCopies.filterKeys { it in kept && (restored == null || it !in incoming) } +
        restored?.agyFragmentCopies.orEmpty().filterKeys { it in incoming }
    val returned = versions - previous.messageNodes.flatMapTo(hashSetOf()) { node -> node.messages.map { it.id.toString() } }
    val selected = incoming.mapTo(hashSetOf()) { kept.getValue(it).currentMessage.id.toString() }
    val receipts = restored?.let { it.agyCarried + it.agyPartlyCarried + it.agyOmitted }.orEmpty()
    val replaced = (returned + selected).intersect(receipts)
    fun restoredVersions(current: Set<String>, old: Set<String>?) =
        (current.intersect(versions) - replaced) + old.orEmpty().intersect(replaced)
    val first = when {
        restored != null && restored.agyFirstNode in incoming && restored.agyBindingId == cli.agyBindingId &&
            restored.agyBindingStatus == cli.agyBindingStatus -> restored.agyFirstNode
        cli.agyFirstNode == null || cli.agyFirstNode in kept -> cli.agyFirstNode
        else -> before.dropWhile { it.id.toString() != cli.agyFirstNode }
            .firstOrNull { it.id.toString() in kept }?.id?.toString()
    }
    return copy(cliSession = cli.copy(
        agyQuestionByAnswer = owners,
        agyCarriedByQuestion = groups,
        agyHistoryCopies = copies,
        agyFragmentCopies = fragments,
        agyFirstNode = first ?: cli.agyFirstNode?.takeIf { cli.agyBindingStatus == "NEEDS_CHOICE" },
        agyCarried = restoredVersions(cli.agyCarried, restored?.agyCarried),
        agyPartlyCarried = restoredVersions(cli.agyPartlyCarried, restored?.agyPartlyCarried),
        agyOmitted = restoredVersions(cli.agyOmitted, restored?.agyOmitted),
    ))
}

internal fun resolveVersion(node: MessageNode, ref: HistoryRef): MessageNode {
    val index = node.messages.indices.singleOrNull { node.messages[it].id == ref.messageId }
    if (node.id != ref.nodeId || index == null) throw MutationConflictException("FORK_PREFIX_CHANGED")
    return if (index == node.selectIndex) node else node.copy(selectIndex = index)
}

internal data class ForkPrefix(
    val path: List<MessageNode>,
    val baseline: Conversation?,
    val policy: ContextPolicy,
    val stamp: String,
    val generation: Long,
)

private fun MessageDigest.addField(value: String) {
    val bytes = value.encodeToByteArray()
    update("${bytes.size}:".encodeToByteArray())
    update(bytes)
}

// Published messages are immutable. Reuse their content hashes when a stream only replaces the last message.
private val forkContentHashes = WeakHashMap<UIMessage, ByteArray>()

private fun UIMessage.forkContentHash(): ByteArray {
    synchronized(forkContentHashes) { forkContentHashes[this]?.let { return it } }
    val digest = MessageDigest.getInstance("SHA-256")
    digest.addField(id.toString())
    digest.addField(role.name)
    digest.addField(literalInput.toString())
    digest.addField(stopReason?.name.orEmpty())
    digest.addField(cliHistoryStatus.orEmpty())
    digest.addField(cliToolScope.orEmpty())
    digest.addField(JsonInstant.encodeToString(stopped))
    digest.addField(isContextCheckpoint.toString())
    digest.addField(JsonInstant.encodeToString(checkpointMeta))
    fun addParts(items: List<UIMessagePart>) {
        for ((index, part) in items.withIndex()) {
            if (part is UIMessagePart.Reasoning) continue
            digest.addField(index.toString())
            when (part) {
                is UIMessagePart.Text -> {
                    digest.addField("text")
                    digest.addField(part.text)
                    digest.addField(JsonObject(part.metadata.orEmpty() - "tool_result").toString())
                }
                is UIMessagePart.Tool -> {
                    digest.addField("tool")
                    digest.addField(part.toolCallId)
                    digest.addField(part.toolName)
                    digest.addField(part.input)
                    digest.addField(JsonInstant.encodeToString(part.approvalState))
                    digest.addField(part.startedAt?.toString().orEmpty())
                    digest.addField(JsonObject(part.metadata.orEmpty() - "tool_result" - TOOL_REVIEW).toString())
                    digest.addField(JsonObject(part.review.orEmpty() - "tool_result").toString())
                    addParts(part.output)
                    digest.addField("end-tool")
                }
                else -> digest.addField(JsonInstant.encodeToString(part))
            }
        }
    }
    addParts(parts)
    return digest.digest().also { synchronized(forkContentHashes) { forkContentHashes[this] = it } }
}

internal fun Conversation.forkPrefixStamps(policy: ContextPolicy = ContextJournal.policy(id)): Map<Uuid, String> {
    val applied = policy.selectedExclusions(this)
    val excluded = applied.excluded.groupBy { it.substringBefore('/') }
    val changes = applied.temporary.entries.filter { it.key.startsWith("message/") }
        .groupBy { it.key.substringAfter('/').substringBefore('/') }
    val digest = MessageDigest.getInstance("SHA-256")
    digest.addField(id.toString())
    digest.addField(generation.toString())
    digest.addField(assistantId.toString())
    val restricted = cliSession?.hasRestrictedAgyHistory == true
    digest.addField(restricted.toString())
    digest.addField(JsonInstant.encodeToString(applied.copy(
        disabledTools = applied.disabledTools.sorted().toSet(),
        excluded = emptySet(), corrections = emptyMap(), invalidated = emptySet(), compressionHint = null,
        temporary = applied.temporary.filterKeys { !it.startsWith("message/") }.toSortedMap(),
    )))
    return buildMap {
        var question: String? = null
        for ((index, node) in messageNodes.withIndex()) {
            val message = node.currentMessage
            val key = message.id.toString()
            val nodeKey = node.id.toString()
            digest.addField(nodeKey)
            digest.update(message.forkContentHash())
            if (restricted) digest.addField((nodeKey == cliSession.agyFirstNode).toString())
            val owner = cliSession?.agyQuestionByAnswer?.get(nodeKey)
            digest.addField(if (message.role == MessageRole.ASSISTANT) owner ?: question.orEmpty() else "")
            if (!message.isContextCheckpoint && !message.isSynthetic &&
                !AcpParts.isLocalRecord(message, messageNodes.getOrNull(index + 1)?.currentMessage)
            ) question = nodeKey.takeIf { message.role == MessageRole.USER }
            digest.addField(cliSession?.agyCarriedByQuestion?.get(nodeKey).orEmpty().joinToString(","))
            digest.addField((key in cliSession?.agyOmitted.orEmpty()).toString())
            digest.addField((key in cliSession?.agyPartlyCarried.orEmpty()).toString())
            digest.addField((key in cliSession?.agyCarried.orEmpty()).toString())
            digest.addField(excluded[key].orEmpty().sorted().joinToString(","))
            digest.addField(applied.corrections[key].orEmpty())
            digest.addField((key in applied.invalidated).toString())
            for ((name, rule) in changes[key].orEmpty().sortedBy { it.key }) {
                digest.addField(name)
                digest.addField(JsonInstant.encodeToString(rule))
            }
            val prefix = digest.digest()
            put(node.id, prefix.toHexString())
            digest.update(prefix)
        }
    }
}

internal fun resolveForkPrefix(
    source: Conversation,
    messageId: Uuid,
    seen: List<HistoryRef>? = null,
    expectedGeneration: Long? = null,
    expectedPrefix: String? = null,
): ForkPrefix {
    val nodes = source.messageNodes
    val end = nodes.indices.singleOrNull { index -> nodes[index].messages.any { it.id == messageId } }
        ?: throw MutationConflictException("FORK_PREFIX_CHANGED")
    if (source.deletedAt != null || expectedGeneration != null && expectedGeneration != source.generation ||
        seen != null && (seen.size != end + 1 || seen.last().messageId != messageId)
    ) throw MutationConflictException("FORK_PREFIX_CHANGED")
    val chosen = hashSetOf<Uuid>()
    val path = nodes.take(end + 1).mapIndexed { index, node ->
        val ref = seen?.get(index) ?: HistoryRef(node.id, if (index == end) messageId else node.currentMessage.id)
        // An ancestor of a parked tail must be resolved by the repository before this linear check.
        if (!chosen.add(ref.messageId) ||
            index < end && node.id in source.replyAnchorIds && node.currentMessage.id != ref.messageId
        ) {
            throw MutationConflictException("FORK_PREFIX_CHANGED")
        }
        resolveVersion(node, ref)
    }
    val view = source.copy(messageNodes = path)
    val policy = ContextJournal.policy(source.id).selectedExclusions(view)
    val stamp = view.forkPrefixStamps(policy).getValue(path.last().id)
    if (expectedPrefix != null && expectedPrefix != stamp) throw MutationConflictException("FORK_PREFIX_CHANGED")
    val cli = source.cliSession
    val baseline = source.takeIf {
        cli?.agentId == CliAgent.AGY && cli.acpSessionId != null && !cli.needsHistorySeed && cli.agyProjectionBase == null
    }
    return ForkPrefix(path, baseline, policy, stamp, source.generation)
}

internal fun Conversation.withForkedAgyHistory(source: Conversation, nodeMap: Map<Uuid, Uuid>): Conversation {
    val original = source.cliSession?.takeIf { it.agentId == CliAgent.AGY }
    val children = messageNodes.associateBy { it.id }
    val selected = source.copy(messageNodes = source.messageNodes.map { node ->
        val child = nodeMap[node.id]?.let(children::get) ?: return@map node
        resolveVersion(node, HistoryRef(node.id, child.currentMessage.id))
    })
    val targetIndex = selected.messageNodes.indexOfLast { it.id in nodeMap }
    val target = selected.messageNodes[targetIndex]
    val permitted = selected.permittedHistory()
    val eligible = selected.messageNodes.filter {
        it.id in nodeMap && (permitted == null || it.currentMessage.id in permitted)
    }.mapTo(hashSetOf()) { it.id.toString() }
    val delivery = original?.let { AgyHistoryOwnership(selected) }
    val mapped = nodeMap.entries.associate { (from, to) -> from.toString() to to.toString() }
    val held = buildSet {
        if (delivery == null) return@buildSet
        for (node in selected.messageNodes) {
            if (node.id !in nodeMap) continue
            if (permitted != null && node.currentMessage.id !in permitted) {
                node.messages.filter { it.cliHistoryStatus == "unsent" }.mapTo(this) { it.id.toString() }
            }
            for ((index, message) in node.messages.withIndex()) {
                if (message.cliHistoryStatus == "uncertain" && message.stopped == null ||
                    delivery.held(if (index == node.selectIndex) node else node.copy(selectIndex = index))
                ) {
                    add(message.id.toString())
                }
            }
        }
    }
    // The explicit question and any pieces cut off from their host become the child's first material.
    val reset = buildSet {
        if (original == null) return@buildSet
        if (target.role == MessageRole.USER && target.id.toString() in eligible &&
            !target.currentMessage.isContextCheckpoint &&
            !selected.isAgyLocalCommand(target.currentMessage.id)
        ) add(target.id.toString())
        for ((host, carried) in original.agyCarriedByQuestion) {
            if (host !in mapped || host in this) addAll(carried.filter { it in eligible })
        }
    }
    val resetNodes = reset.mapNotNullTo(hashSetOf()) { mapped[it] }
    val keep = mapped - reset
    val allMessages = messageNodes.flatMapTo(hashSetOf()) { node -> node.messages.map { it.id.toString() } }
    val keptMessages = allMessages - messageNodes.filter { it.id.toString() in resetNodes }
        .flatMap { it.messages }.map { it.id.toString() }.toSet()
    // A legacy terminal command may lose its identifying output right at the cut.
    val local = if (target.role == MessageRole.USER && selected.isAgyLocalCommand(target.currentMessage.id)) {
        selected.markShellBeforeRemoval(targetIndex).messageNodes[targetIndex].currentMessage
    } else null
    val nodes = messageNodes.map { node ->
        val staged = node.id.toString() in resetNodes
        node.copy(isFavorite = false, messages = node.messages.map { message ->
            val meta = message.checkpointMeta
            val key = message.id.toString()
            when {
                meta != null -> {
                    val missing = listOfNotNull(meta.rangeStartNodeId, meta.rangeEndNodeId, meta.supersededCheckpointNodeId)
                        .any { it !in nodeMap }
                    val mappedSummary = message.copy(
                        cliHistoryStatus = if (missing && !message.isClearContextCheckpoint) "stale" else message.cliHistoryStatus,
                        checkpointMeta = meta.copy(
                            rangeStartNodeId = meta.rangeStartNodeId?.let(nodeMap::get),
                            rangeEndNodeId = meta.rangeEndNodeId?.let(nodeMap::get),
                            supersededCheckpointNodeId = meta.supersededCheckpointNodeId?.let(nodeMap::get),
                            anchorUserMessageId = meta.anchorUserMessageId?.takeIf { it in allMessages },
                        ),
                    )
                    if (missing && !message.isClearContextCheckpoint) mappedSummary.withSummarySource(null) else mappedSummary
                }
                local != null && message.id == local.id -> message.copy(parts = local.parts)
                staged && !message.isCancelledUnsent && key !in held &&
                    key !in original?.agyOmitted.orEmpty() && key !in original?.agyPartlyCarried.orEmpty() -> message.copy(
                    cliHistoryStatus = "unsent",
                    parts = CliInput.stripAgyCommand(message.parts),
                    literalInput = message.literalInput || CliInput.hasCommandHead(message.agyBodyParts().joinToString("")),
                )
                else -> message
            }
        })
    }
    if (original == null) return copy(messageNodes = nodes)
    val owners = original.agyQuestionByAnswer.mapNotNull { (answer, question) ->
        val nextAnswer = keep[answer] ?: return@mapNotNull null
        nextAnswer to (keep[question] ?: Uuid.NIL.toString())
    }.toMap()
    val groups = original.agyCarriedByQuestion.mapNotNull { (host, carried) ->
        val nextHost = keep[host] ?: return@mapNotNull null
        nextHost to carried.mapNotNull(keep::get)
    }.toMap()
    val historyCopies = original.agyHistoryCopies.mapNotNull { (host, digest) ->
        keep[host]?.let { it to digest }
    }.toMap()
    return copy(messageNodes = nodes, cliSession = cliSession?.reset()?.copy(
        historyFingerprint = null,
        permissionModeExplicit = false,
        agyBindingStatus = original.agyBindingStatus?.takeIf { original.hasRestrictedAgyHistory },
        agyFirstNode = original.agyFirstNode?.let { first ->
            mapped[first] ?: Uuid.NIL.toString().takeIf { original.agyBindingStatus == "NEEDS_CHOICE" }
        },
        agyHistoryCopies = historyCopies,
        agyCarriedByQuestion = groups,
        agyQuestionByAnswer = owners,
        agyCarried = original.agyCarried.intersect(keptMessages),
        agyPartlyCarried = original.agyPartlyCarried.intersect(allMessages),
        agyOmitted = original.agyOmitted.intersect(allMessages) + held,
        mcpAliases = original.mcpAliases,
    ))
}

internal fun Conversation.isAgyLocalCommand(messageId: Uuid): Boolean {
    val index = messageNodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }
    if (index < 0) return false
    return AcpParts.isLocalRecord(messageNodes[index].currentMessage, messageNodes.getOrNull(index + 1)?.currentMessage)
}

internal fun Conversation.markShellBeforeRemoval(index: Int): Conversation {
    val message = messageNodes[index].currentMessage
    if (!isAgyLocalCommand(message.id)) return this
    val peer = if (message.role == MessageRole.USER) index + 1 else index - 1
    val other = messageNodes.getOrNull(peer)?.currentMessage ?: return this
    val command = if (message.role == MessageRole.USER) message else other
    val output = if (message.role == MessageRole.USER) other else message
    if (!AcpParts.isLocalRecord(command, output) || AcpParts.isLocalRecord(command)) return this
    val pair = output.getTools().singleOrNull()?.toolCallId ?: return this
    return copy(messageNodes = messageNodes.mapIndexed { position, node ->
        if (position != peer && position != index) node else node.copy(messages = node.messages.map {
            if (it.id == node.currentMessage.id) AcpParts.run { it.tagLocalCommand(pair) } else it
        })
    })
}

internal fun Conversation.excludedAgyQuestion(message: UIMessage): Set<String> {
    if (cliSession?.agentId != CliAgent.AGY) return emptySet()
    val question = agyQuestion(message) ?: return emptySet()
    val excluded = ContextJournal.policy(id).excluded
    return getMessageNodeByMessageId(question.id)?.messages.orEmpty().map { it.id.toString() }.intersect(excluded)
}

internal fun Conversation.agyQuestion(message: UIMessage): UIMessage? {
    val nodes = messageNodes.withoutLocalCommands()
    val index = nodes.indexOfFirst { it.currentMessage.id == message.id }
    if (index < 0 || message.isContextCheckpoint || message.isSynthetic) return null
    if (message.role == MessageRole.USER) return nodes[index].currentMessage
    if (message.role != MessageRole.ASSISTANT) return null
    val owner = cliSession?.agyQuestionByAnswer?.get(nodes[index].id.toString())
    val prefix = nodes.subList(0, index)
    val question = if (owner != null) prefix.singleOrNull { it.id.toString() == owner }
    else prefix.lastOrNull {
        !it.currentMessage.isContextCheckpoint && !it.currentMessage.isSynthetic &&
            (it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT)
    }
    return question?.currentMessage?.takeIf { it.role == MessageRole.USER && !it.isContextCheckpoint && !it.isSynthetic }
}

internal fun Conversation.agyFollowing(question: UIMessage): List<Uuid> {
    val nodes = messageNodes.withoutLocalCommands()
    val start = nodes.indexOfFirst { it.currentMessage.id == question.id } + 1
    val next = (start until nodes.size).firstOrNull {
        !nodes[it].currentMessage.isContextCheckpoint && !nodes[it].currentMessage.isSynthetic
    }
    val answer = next?.let { nodes[it].currentMessage }
    val from = if (next != null && answer?.role == MessageRole.ASSISTANT && agyQuestion(answer)?.id == question.id) {
        next + 1
    } else start
    return nodes.drop(from).map { it.currentMessage.id }
}

private fun UIMessage.bodyStart(): Int =
    if (role == MessageRole.ASSISTANT) parts.indexOfLast {
        it is UIMessagePart.Tool && it.toolName != AcpParts.PLAN_TOOL || it is UIMessagePart.ServerTool
    } + 1 else 0

private fun UIMessage.bodySlots(): List<Int> {
    val saved = stopped?.bodySlots
    val slots = sourceSlots
    val start = bodyStart()
    return parts.indices.filter { index ->
        parts[index] is UIMessagePart.Text && (if (saved == null) index >= start
            else (if (slots == null) index else slots.getOrNull(index)) in saved)
    }
}

internal fun UIMessage.freezeAgyStop(): UIMessage {
    if (stopped != null || role != MessageRole.ASSISTANT || isSynthetic || isContextCheckpoint ||
        AcpParts.isLocalRecord(this)
    ) return this
    val visible = parts.map { part ->
        if (part is UIMessagePart.Text) part.editedAgyText(displayTextOf(part, streaming = true)) else part
    }
    val slots = bodySlots().filter { (visible[it] as UIMessagePart.Text).text.isNotEmpty() }
    val body = slots.takeIf { indices ->
        indices.any { (visible[it] as UIMessagePart.Text).text.hasVisibleAgyText() }
    }.orEmpty()
    return copy(parts = visible, stopReason = MessageStopReason.INCOMPLETE, stopped = UIMessage.Stopped(id, body))
}

private fun Conversation.dependentSummaries(index: Int): List<MessageNode> {
    val source = messageNodes[index]
    val positions = messageNodes.withIndex().associate { it.value.id to it.index }
    val affected = mutableSetOf(source.id)
    val result = mutableListOf<MessageNode>()
    var previous = -1
    for ((position, node) in messageNodes.withIndex()) {
        val summary = node.currentMessage
        if (!summary.activeCheckpoint) continue
        val meta = summary.checkpointMeta
        if (position > index && !summary.isClearContextCheckpoint) {
            val start = meta?.rangeStartNodeId?.let(positions::get) ?: if (meta?.fromOriginal == true) 0 else previous + 1
            val end = meta?.rangeEndNodeId?.let(positions::get) ?: position - 1
            val prior = meta?.supersededCheckpointNodeId ?: messageNodes.getOrNull(previous)?.id
            val inherits = meta?.fromOriginal != true && prior in affected &&
                messageNodes.getOrNull(previous)?.currentMessage?.isClearContextCheckpoint != true
            if (inherits || !source.currentMessage.isContextCheckpoint && index in start..end) {
                result += node
                affected += node.id
            }
        }
        previous = position
    }
    return result
}

internal fun Conversation.affectedByEdit(messageId: Uuid, replacement: UIMessage? = null): List<MessageNode> {
    if (cliSession?.agentId != CliAgent.AGY) {
        return affectedCheckpointsForMessage(messageNodes, messageId)
    }
    val index = messageNodes.indexOfFirst { it.currentMessage.id == messageId }
    if (index < 0 || isAgyLocalCommand(messageId)) return emptyList()
    val current = messageNodes[index].currentMessage
    if (current.isClearContextCheckpoint || current.isContextCheckpoint && replacement == null ||
        replacement != null && current.id == replacement.id && current.sameAgyBody(replacement)
    ) return emptyList()
    return dependentSummaries(index)
}

private const val SUMMARY_SOURCE = "rk_agy_summary_source"
private const val SUMMARY_MANUAL = "rk_agy_summary_manual"

internal val UIMessage.agySummarySource: String?
    get() = (parts.firstOrNull()?.metadata?.get(SUMMARY_SOURCE) as? JsonPrimitive)?.content

internal fun Conversation.summaryNodes(nodes: List<MessageNode> = messageNodes): List<MessageNode> {
    val cli = cliSession
    if (cli?.agentId != CliAgent.AGY) return nodes
    val delivery = AgyHistoryOwnership(this)
    val allowed = permittedHistory()
    return nodes.withoutLocalCommands().mapNotNull { node ->
        if (allowed != null && node.currentMessage.id !in allowed) return@mapNotNull null
        delivery.project(node, null)?.takeUnless { cli.awaitingHistory(it.currentMessage) }
    }
}

internal fun List<MessageNode>.summarySource(index: Int, projected: Map<Uuid, MessageNode>? = null): String {
    val summary = this[index].currentMessage
    val meta = summary.checkpointMeta
    val before = subList(0, index)
    fun position(id: Uuid) = before.indexOfLast { it.id == id }.takeIf { it >= 0 }
    val prior = meta?.supersededCheckpointNodeId?.let(::position)
        ?: before.indexOfLast { it.currentMessage.activeCheckpoint }
    val clear = before.indexOfLast { it.currentMessage.activeCheckpoint && it.currentMessage.isClearContextCheckpoint }
    val start = meta?.rangeStartNodeId?.let(::position) ?: if (meta?.fromOriginal == true) 0 else prior + 1
    val end = meta?.rangeEndNodeId?.let(::position) ?: index - 1
    val sources = buildList {
        if (prior > clear && meta?.fromOriginal != true) add(before[prior])
        for (i in maxOf(start, clear + 1)..end) {
            if (!before[i].currentMessage.isContextCheckpoint) add(before[i])
        }
    }
    val messages = sources.withoutLocalCommands().mapNotNull { node ->
        val message = if (projected == null) node.currentMessage else projected[node.id]?.currentMessage
            ?: return@mapNotNull null
        if (message.isCancelledUnsent) return@mapNotNull null
        if (message.parts.none { it.agyFileDigest != null || it is UIMessagePart.ServerTool }) message
        else message.copy(parts = message.parts.map { part ->
            when (part) {
                is UIMessagePart.ServerTool -> UIMessagePart.Text(JsonInstant.encodeToString(part))
                else -> part.agyFileDigest?.let { part.identifiedFile(it, "digest:$it") } ?: part
            }
        })
    }
    return CliPrompts.historyFingerprint(messages)
}

private fun UIMessage.withSummarySource(source: String?): UIMessage {
    val first = parts.firstOrNull() as? UIMessagePart.Text ?: return this
    val metadata = first.metadata.orEmpty().toMutableMap()
    if (source == null) metadata.remove(SUMMARY_SOURCE) else metadata[SUMMARY_SOURCE] = JsonPrimitive(source)
    if (cliHistoryStatus == "manual") metadata[SUMMARY_MANUAL] = JsonPrimitive(true)
    return copy(parts = listOf(first.copy(metadata = JsonObject(metadata))) + parts.drop(1))
}

internal fun Conversation.withAgySummarySource(index: Int): Conversation {
    val prefix = copy(messageNodes = messageNodes.take(index))
    val view = ContextJournal.policy(id).project(prefix).withoutProjectHistory()
    val projected = prefix.summaryNodes(view.messageNodes).associateBy { it.id }
    val node = messageNodes[index]
    val summary = node.currentMessage.withSummarySource(messageNodes.summarySource(index, projected))
    return copy(messageNodes = messageNodes.toMutableList().apply {
        set(index, node.copy(messages = node.messages.toMutableList().apply { set(node.selectIndex, summary) }))
    })
}

internal fun Conversation.editAgySummary(index: Int, body: String): Conversation {
    val node = messageNodes[index]
    val original = node.currentMessage
    if (original.toRawText() == body && original.cliHistoryStatus == "manual") return this
    val (parts, fields) = original.withAgyBody(body, emptyList(), node.storedExtensions[original.id])
    val edited = original.copy(
        id = Uuid.random(), parts = parts, cliHistoryStatus = "manual",
        cliInput = emptyList(), cliNotices = emptyList(), stopped = null, stopReason = null,
    )
    val base = markDependentSummaries(index)
    val versions = node.copy(
        messages = node.messages + edited,
        selectIndex = node.messages.size,
        storedExtensions = if (fields == null) node.storedExtensions else node.storedExtensions + (edited.id to fields),
    )
    return base.copy(messageNodes = base.messageNodes.toMutableList().apply { set(index, versions) })
        .withAgySummarySource(index)
}

internal fun Conversation.markDependentSummaries(nodeIndex: Int, source: Conversation = this): Conversation {
    val affected = source.dependentSummaries(nodeIndex).mapTo(HashSet()) { it.id }
    if (affected.isEmpty()) return this
    val positions = source.messageNodes.withIndex().associate { it.value.id to it.index }
    val projected by lazy {
        val view = ContextJournal.policy(id).project(source).withoutProjectHistory()
        source.summaryNodes(view.messageNodes).associateBy { it.id }
    }
    return copy(messageNodes = messageNodes.map { node ->
        if (node.id !in affected) node else node.copy(messages = node.messages.mapIndexed { i, message ->
            if (i != node.selectIndex) message else {
                val stamped = if (message.agySummarySource != null || node.id !in projected) message
                    else message.withSummarySource(source.messageNodes.summarySource(positions.getValue(node.id), projected))
                stamped.copy(cliHistoryStatus = "stale")
            }
        })
    })
}

// Re-evaluate in order so an invalid predecessor cannot survive through a later summary.
internal fun Conversation.validAgySummaries(nodes: List<MessageNode>): List<MessageNode> {
    val effective = nodes.associateByTo(linkedMapOf()) { it.id }
    val inputs = summaryNodes(copy(messageNodes = nodes).withoutProjectHistory().messageNodes)
        .associateByTo(hashMapOf()) { it.id }
    for ((index, node) in messageNodes.withIndex()) {
        val projected = effective[node.id] ?: continue
        val summary = projected.currentMessage
        if (!summary.isContextCheckpoint || summary.isClearContextCheckpoint) continue
        val expected = summary.agySummarySource ?: messageNodes.summarySource(index)
        if (node.id !in inputs || messageNodes.summarySource(index, inputs) != expected) {
            effective.remove(node.id)
            inputs.remove(node.id)
        } else if (summary.cliHistoryStatus == "stale") {
            val manual = summary.parts.firstOrNull()?.metadata?.get(SUMMARY_MANUAL) == JsonPrimitive(true)
            val restored = projected.copy(messages = projected.messages.toMutableList().apply {
                set(projected.selectIndex, summary.copy(cliHistoryStatus = "manual".takeIf { manual }))
            })
            effective[node.id] = restored
            inputs[node.id] = restored
        }
    }
    return effective.values.toList()
}

internal fun UIMessage.agyBodyParts() = bodySlots().map { (parts[it] as UIMessagePart.Text).text }

internal fun UIMessage.agyRevisionText(): String? {
    if (isSynthetic || isContextCheckpoint || role != MessageRole.USER && role != MessageRole.ASSISTANT) return null
    return agyBodyParts().joinToString("")
        .takeIf { it.isNotBlank() }
}

internal fun UIMessage.isAgyAttachmentOnlyUser(): Boolean =
    !isSynthetic && !isContextCheckpoint && role == MessageRole.USER &&
        agyRevisionText() == null && parts.any { it.agyFileUrl != null }

internal fun UIMessage.canEditAgyMessage(): Boolean =
    agyRevisionText() != null || isAgyAttachmentOnlyUser()

internal fun UIMessage.agyEditableTextSlots(): List<Int> =
    if (canEditAgyMessage() && !AcpParts.isLocalRecord(this)) bodySlots() else emptyList()

internal fun extractAgyEditedFragments(
    original: UIMessage,
    editedParts: List<UIMessagePart>,
    textSlots: List<Int>? = null,
): List<String>? {
    if (!original.canEditAgyMessage()) return null
    val slots = original.agyEditableTextSlots()
    val bodyCount = slots.size
    if (textSlots != null) {
        if (textSlots.isEmpty() || textSlots.size != editedParts.size ||
            !textSlots.zipWithNext().all { (left, right) -> left < right }
        ) return null
        val merged = original.agyBodyParts().toMutableList()
        for ((index, slot) in textSlots.withIndex()) {
            val position = slots.binarySearch(slot)
            if (position < 0) return null
            merged[position] = (editedParts[index] as? UIMessagePart.Text)?.text ?: return null
        }
        return merged.takeIf { texts ->
            texts.any(String::isNotBlank) || original.role == MessageRole.USER && original.parts.any { it.agyFileUrl != null }
        }
    }
    if (editedParts.all { it is UIMessagePart.Text }) {
        val texts = editedParts.map { (it as UIMessagePart.Text).text }
        return texts.takeIf { it.size == 1 || (bodyCount > 0 && it.size == bodyCount) }
    }
    val origStart = original.bodyStart()
    val editStart = if (original.role == MessageRole.ASSISTANT) {
        original.copy(parts = editedParts).bodyStart()
    } else 0
    val origPrefix = original.parts.take(origStart).filterNot { it is UIMessagePart.Reasoning }
    val editPrefix = editedParts.take(editStart).filterNot { it is UIMessagePart.Reasoning }
    if (!origPrefix.sameAgyParts(editPrefix)) return null

    fun splitByFixed(parts: List<UIMessagePart>): Pair<List<UIMessagePart>, List<List<String>>> {
        val fixed = mutableListOf<UIMessagePart>()
        val gaps = mutableListOf(mutableListOf<String>())
        for (part in parts) {
            when (part) {
                is UIMessagePart.Reasoning -> continue
                is UIMessagePart.Text -> gaps.last().add(part.text)
                else -> {
                    fixed.add(part)
                    gaps.add(mutableListOf())
                }
            }
        }
        return fixed to gaps
    }

    val (origFixed, origGaps) = splitByFixed(original.parts.drop(origStart))
    val (editFixed, editGaps) = splitByFixed(editedParts.drop(editStart))
    if (!origFixed.sameAgyParts(editFixed)) return null
    if (bodyCount == 0) {
        return listOf(editGaps.flatten().joinToString(""))
    }
    val fragments = mutableListOf<String>()
    for (g in origGaps.indices) {
        val expected = origGaps[g].size
        val actual = editGaps[g]
        when {
            expected == 0 && actual.isEmpty() -> Unit
            expected == 0 -> return null
            actual.size == expected -> fragments.addAll(actual)
            expected == 1 && actual.isEmpty() -> fragments.add("")
            else -> return null
        }
    }
    return fragments
}

private val staleTextFields = setOf(
    "thoughtSignature", "signature", "signature_type", "interactions_signature", "interactions_exchange_key",
    "interactions_step_index", "interactions_content_index", "codex_item", "codex_account", "rk_agy_content",
    "codemode_approval_grant", "codemode_pending_snapshot", "codemode_store_writes",
)

internal fun UIMessagePart.Text.editedAgyText(value: String): UIMessagePart.Text {
    if (value == text) return this
    val kept = metadata?.minus(staleTextFields)?.takeIf { it.isNotEmpty() }
    return copy(text = value, metadata = kept?.let(::JsonObject))
}

/** The editor owns only the final prose. Attachments and completed actions come from the saved version. */
private fun UIMessage.withAgyBody(
    body: String,
    fragments: List<String>,
    extensions: JsonObject?,
    removed: Set<Int> = emptySet(),
): Pair<List<UIMessagePart>, JsonObject?> {
    val editable = bodySlots()
    val originalText = editable.map { (parts[it] as UIMessagePart.Text).text }
    val unchanged = if (fragments.isEmpty()) body == originalText.joinToString("") else fragments == originalText
    val replacements = when {
        unchanged -> originalText
        fragments.isNotEmpty() -> fragments
        body.isNotEmpty() || originalText.isNotEmpty() -> listOf(body)
        else -> emptyList()
    }
    val oldFields = extensions?.get("parts") as? JsonArray
    val newFields = oldFields?.let { mutableListOf<JsonElement>() }
    val result = buildList {
        fun insert(text: String) {
            if (text.isEmpty()) return
            add(UIMessagePart.Text(text))
            newFields?.add(JsonNull)
        }
        var slot = 0
        if (originalText.isEmpty() && replacements.isNotEmpty()) insert(replacements[slot++])
        for ((index, part) in parts.withIndex()) {
            if (part is UIMessagePart.Reasoning || index in removed) continue
            val retained = if (index == editable.getOrNull(slot) && part is UIMessagePart.Text) {
                part.editedAgyText(replacements.getOrNull(slot++) ?: continue)
            } else part
            add(retained)
            if (oldFields != null) {
                val fields = oldFields.getOrNull(index) ?: JsonNull
                newFields?.add(if (part !== retained && fields is JsonObject) JsonObject(fields - staleTextFields) else fields)
            }
        }
        for (extra in replacements.drop(slot)) insert(extra)
    }
    val fields = extensions?.let {
        val kept = it - setOf("cliInput", "cliNotices", "stopped", "codex", "codexTiming", "usage", "lastUsage")
        JsonObject(if (newFields == null) kept else kept + ("parts" to JsonArray(newFields)))
    }
    return result to fields
}

internal fun Conversation.editAgyText(
    messageId: Uuid,
    text: String,
    fragments: List<String> = emptyList(),
    removedAttachmentSlots: List<Int> = emptyList(),
): Conversation {
    val node = checkNotNull(getMessageNodeByMessageId(messageId))
    val original = node.currentMessage
    val removed = removedAttachmentSlots.toSet()
    require(removed.isEmpty() || original.role == MessageRole.USER && removed.size == removedAttachmentSlots.size &&
        removed.all { original.parts.getOrNull(it)?.agyFileUrl != null })
    val allowsEmpty = original.role == MessageRole.USER &&
        original.parts.indices.any { it !in removed && original.parts[it].agyFileUrl != null } &&
        (original.agyRevisionText() != null || removed.isNotEmpty())
    require(original.id == messageId && original.canEditAgyMessage() && (text.isNotBlank() || allowsEmpty))
    require(!isAgyLocalCommand(messageId) && CompanionRevision.of(original)?.complete != false)
    val (parts, fields) = original.withAgyBody(text, fragments, node.storedExtensions[messageId], removed)
    val (versions, _) = applyEditedMessageNodes(messageNodes, messageId, parts, isCli = false)
    val commandLike = CliInput.hasCommandHead(text) || fragments.firstOrNull { it.isNotBlank() }?.let(CliInput::hasCommandHead) == true
    val updated = versions.map {
        if (it.id != node.id) it else {
            val content = CliInput.stripAgyCommand(it.currentMessage.parts.withoutMessageRecord(CompanionRevision.KEY))
            val safe = content.map parts@{ part ->
                if (part !is UIMessagePart.Tool) return@parts part
                val metadata = part.metadata.orEmpty().toMutableMap()
                metadata.remove("codemode_approval_grant")
                metadata.remove("codemode_pending_snapshot")
                metadata.remove("tool_result")
                metadata.remove("fork_tool_receipt")
                if (COLLABORATION_GRANT in metadata) metadata[COLLABORATION_GRANT] = JsonPrimitive("")
                part.review?.let { review -> metadata[TOOL_REVIEW] = JsonObject(review - "tool_result" - "decisionId") }
                part.copy(
                    metadata = metadata.takeIf { values -> values.isNotEmpty() }?.let(::JsonObject),
                    output = if (part.isExecuted) part.output else closedPendingToolOutput(part, UNRESUMABLE_TOOL_CALL_REASON),
                )
            }
            val replacement = it.currentMessage.copy(
                parts = safe,
                literalInput = original.literalInput || original.role == MessageRole.USER && commandLike,
                chatModelOverrideId = original.chatModelOverrideId,
                cliToolScope = original.cliToolScope,
                stopReason = if (original.stopped == null) null else MessageStopReason.INCOMPLETE,
                stopped = original.stopped?.copy(bodySlots = it.currentMessage.bodySlots()),
                // 中间已取消的问题改了也仍未发送；最后一条改完可以直接回答，不再算取消。
                cliHistoryStatus = original.cliHistoryStatus?.takeIf {
                    original.stopped != null && it == "uncertain" ||
                        original.role == MessageRole.USER && (it != "cancelled" || messageNodes.last().id != node.id)
                },
            )
            it.copy(
                messages = node.messages + replacement,
                storedExtensions = if (fields == null) node.storedExtensions else node.storedExtensions + (replacement.id to fields),
            )
        }
    }
    return copy(messageNodes = updated)
}

private fun selectionDigest(nodes: List<MessageNode>, cli: ConversationCliSession?): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fun parts(values: List<UIMessagePart>) {
        values.forEachIndexed { index, part ->
            when (part) {
                is UIMessagePart.Tool -> {
                    digest.addField("tool/$index/${part.startsStep}")
                    part.issuedWorkspaceIdentity?.let {
                        digest.addField(it.workspaceId)
                        digest.addField(it.stableId)
                        digest.addField(it.implementationId)
                        digest.addField(it.mode)
                    }
                    part.review?.let { review ->
                        for (key in listOf("target", "operation", "recipient", "tool", "path")) {
                            digest.addField(review[key]?.toString().orEmpty())
                        }
                    }
                    (part.metadata?.get(AcpParts.META_KEY) as? JsonObject)?.get("commandOrigin")?.let {
                        digest.addField(it.toString())
                    }
                    parts(part.output)
                    digest.addField("end-tool")
                }
                is UIMessagePart.ServerTool -> {
                    digest.addField("server/$index")
                    digest.addField(JsonInstant.encodeToString(part))
                }
                else -> if (part.agyFileUrl != null) {
                    digest.addField("media/$index")
                    digest.addField(part.agyFileDigest ?: "reference")
                }
            }
        }
    }
    digest.addField("agy-selection-v2")
    digest.addField(CliPrompts.historyFingerprint(nodes.map { it.currentMessage }))
    val hosts = cli?.agyCarriedByQuestion.orEmpty().flatMap { (question, group) ->
        group.mapIndexed { index, id -> id to "$question/$index" }
    }.toMap()
    for (node in nodes) {
        val id = node.id.toString()
        val message = node.currentMessage
        digest.addField(id)
        digest.addField(message.id.toString())
        digest.addField(message.role.name)
        digest.addField(message.stopReason?.name.orEmpty())
        message.stopped?.let { digest.addField(JsonInstant.encodeToString(it)) }
        digest.addField(message.cliHistoryStatus.orEmpty())
        digest.addField(hosts[id].orEmpty())
        digest.addField(cli?.agyQuestionByAnswer?.get(id).orEmpty())
        if (message.isContextCheckpoint) {
            digest.addField(JsonInstant.encodeToString(message.checkpointMeta))
            digest.addField(message.agySummarySource.orEmpty())
        }
        for ((key, group) in message.toolGroups()) {
            digest.addField(key)
            digest.addField(group.last.toString())
        }
        parts(message.parts)
    }
    return digest.digest().toHexString()
}

/** Native history has no rows for local terminal commands. An interrupted question may lack its answer row in Room. */
internal class AgyHistoryEdit(
    private val before: Conversation,
    after: Conversation,
    omitLastQuestion: Boolean,
) {
    data class Fragment(val ref: HistoryRef, val slot: Int, val bytes: Int, val digest: String, val text: String)

    data class ForkRows(val entries: List<Entry>, val keepTurns: Int, val start: Int, val awaiting: List<Uuid>)

    class Selection internal constructor(
        val projected: Conversation,
        val native: Conversation,
        val messages: List<UIMessage>,
        val question: UIMessage?,
        val history: List<UIMessage>,
        val awaiting: List<UIMessage>,
        val pending: List<AgyPendingTurn>,
        val splitInput: Boolean,
        val stoppedTurns: List<AgyPendingTurn> = emptyList(),
        internal val original: Conversation = projected,
    ) {
        private val activeNodes by lazy {
            val ids = messages.mapTo(hashSetOf()) { it.id }
            val clear = projected.messageNodes.lastOrNull { it.currentMessage.isClearContextCheckpoint }
            projected.messageNodes.filter { it === clear || it.currentMessage.id in ids }
        }
        private val historyNodes by lazy {
            val ids = history.mapTo(hashSetOf()) { it.id }
            activeNodes.filter { it.currentMessage.id in ids || it.currentMessage.isClearContextCheckpoint }
        }
        val historyHash by lazy { selectionDigest(historyNodes, projected.cliSession) }

        internal val visibleHistory by lazy {
            val permitted = original.permittedHistory()
            if (permitted == null) history else history.filter { it.id in permitted }
        }

        fun stoppedText(visible: List<UIMessage> = visibleHistory): List<Fragment> {
            val allowed = visible.mapTo(hashSetOf()) { it.id }
            return buildList {
                for (node in historyNodes) {
                    val message = node.currentMessage
                    if (message.stopped == null || message.id !in allowed || message.role != MessageRole.ASSISTANT ||
                        message.isContextCheckpoint || message.isSynthetic
                    ) continue
                    val slots = message.sourceSlots
                    val ref = HistoryRef(node.id, message.id)
                    for (index in message.bodySlots()) {
                        val slot = if (slots == null) index else slots.getOrNull(index) ?: continue
                        val text = (message.parts[index] as UIMessagePart.Text).text
                        if (text.isEmpty()) continue
                        val bytes = text.encodeToByteArray()
                        add(Fragment(ref, slot, bytes.size, MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(), text))
                    }
                }
            }
        }

        val hash by lazy {
            val content = if (question == null && awaiting.isEmpty()) historyHash
                else selectionDigest(activeNodes, projected.cliSession)
            CliPrompts.hash(buildString {
                append(content).append('/').append(question?.id)
                for (message in awaiting) append('/').append(message.id)
                for (turn in pending) {
                    append('/').append(turn.questionId).append('/').append(turn.reply).append('/').append(turn.attemptId)
                    append('/').append(JsonInstant.encodeToString(turn.cursor)).append('/').append(turn.includeOnce)
                    for (id in turn.awaiting) append('/').append(id)
                }
            })
        }

        private suspend fun preview(
            selected: List<HistoryRef>,
            target: WorkspaceTarget,
            readAttachments: suspend (UIMessage) -> List<UIMessagePart>,
        ): Pair<HistoryPreview, List<UIMessage>> {
            val requested = selected.toHashSet()
            val refs = mutableListOf<HistoryRef>()
            val chosen = mutableListOf<UIMessage>()
            val stamp = StringBuilder().append(projected.id).append('/').append(historyHash)
                .append('/').append(JsonInstant.encodeToString(target))
            for (node in historyNodes) {
                val message = node.currentMessage
                val ref = HistoryRef(node.id, message.id)
                if (ref !in requested || message.isClearContextCheckpoint) continue
                refs += ref
                stamp.append('/').append(ref.nodeId).append('/').append(ref.messageId)
                if (message.parts.none { it.agyFileUrl != null }) {
                    chosen += message
                    continue
                }
                val measured = readAttachments(message)
                for ((index, part) in message.parts.withIndex()) {
                    if (part.agyFileUrl == null) continue
                    val actual = measured[index].agyFileDigest ?: throw MutationConflictException("CONTEXT_CHANGED")
                    if (part.agyFileDigest != null && part.agyFileDigest != actual) {
                        throw MutationConflictException("CONTEXT_CHANGED")
                    }
                    stamp.append('/').append(index).append('/').append(actual)
                }
                chosen += message.copy(parts = measured)
            }
            if (refs.size != selected.size) throw MutationConflictException("CONTEXT_CHANGED")
            return HistoryPreview(CliPrompts.hash(stamp.toString()), refs, target, mayRepeat = refs.isNotEmpty()) to chosen
        }

        suspend fun historyPreview(
            selected: List<HistoryRef>,
            target: WorkspaceTarget,
            readAttachments: suspend (UIMessage) -> List<UIMessagePart>,
        ): HistoryPreview = preview(selected, target, readAttachments).first

        suspend fun selectedHistory(
            choice: HistoryChoice,
            target: WorkspaceTarget,
            readAttachments: suspend (UIMessage) -> List<UIMessagePart>,
        ): List<UIMessage> {
            if (choice.mode == "CURRENT_ONLY" && choice.selected.isEmpty()) return emptyList()
            if (choice.mode != "SELECTED" || choice.selected.isEmpty()) throw MutationConflictException("CONTEXT_CHANGED")
            val (preview, messages) = preview(choice.selected, target, readAttachments)
            if (choice.selectionStamp != preview.selectionStamp || choice.selected != preview.selected) {
                throw MutationConflictException("CONTEXT_CHANGED")
            }
            return messages
        }
    }

    companion object {
        fun select(chat: Conversation, policy: ContextPolicy, questionId: Uuid?, limit: Int): Selection {
            val cli = checkNotNull(chat.cliSession)
            val delivery = AgyHistoryOwnership(chat)
            val view = policy.project(chat).withoutProjectHistory()
            val projected = view.copy(messageNodes = view.messageNodes.mapNotNull { delivery.project(it, questionId) })
            val active = projected.cliHistoryMessages()
            val messages = active.limitContext(limit)
            val question = messages.firstOrNull { it.id == questionId && it.role == MessageRole.USER && !it.isContextCheckpoint }
            val awaiting = messages.filter { it !== question && cli.awaitingHistory(it) }
            val history = messages.filterNot { it === question || cli.awaitingHistory(it) }
            val nodes = projected.messageNodes.withoutLocalCommands()
            val start = nodes.indexOfLast { it.currentMessage.isClearContextCheckpoint || it.currentMessage.adoptedSummary }
                .coerceAtLeast(0)
            // The window can start inside a single explicit input containing several saved-only messages.
            val clipped = if (messages.size == active.size || cli.agyCarriedByQuestion.isEmpty()) emptySet() else {
                val first = history.firstOrNull { !it.isContextCheckpoint }
                val id = first?.let { projected.getMessageNodeByMessageId(it.id) }?.id?.toString()
                val group = cli.agyCarriedByQuestion.entries.firstOrNull { id == it.key || id in it.value }
                group?.value.orEmpty().takeWhile { it != id }.toSet()
            }
            var splitInput = false
            val native = projected.copy(messageNodes = nodes.drop(start).filterNot {
                if (clipped.isNotEmpty() && it.id.toString() in clipped) {
                    splitInput = true
                    true
                } else it.currentMessage === question || cli.awaitingHistory(it.currentMessage)
            })
            return Selection(projected, native, messages, question, history, awaiting, delivery.pending, splitInput,
                delivery.stoppedTurns, chat)
        }
    }

    private val beforeNodes = before.messageNodes.withoutLocalCommands()
    private val old = before.messageNodes.associateBy { it.id }
    private val nodes = after.messageNodes.withoutLocalCommands().let { all ->
        val cut = all.indexOfLast { it.currentMessage.adoptedSummary || it.currentMessage.isClearContextCheckpoint }
        val boundary = all.getOrNull(cut)
        if (boundary == null || old[boundary.id]?.currentMessage == boundary.currentMessage) all else all.drop(cut)
    }
    private val afterById = nodes.associateBy { it.id }
    private val checkpointEnd = nodes.indexOfLast { it.currentMessage.activeCheckpoint } + 1
    private val beforeCheckpointEnd = beforeNodes.indexOfLast { it.currentMessage.activeCheckpoint } + 1
    private val checkpoint = nodes.getOrNull(checkpointEnd - 1)
    private val beforeCheckpoint = beforeNodes.getOrNull(beforeCheckpointEnd - 1)
    // A native compaction retains the earlier steps under the same session ID.
    // Only the model-facing selection starts at the latest Room checkpoint.
    private val beforeNonCheckpoint = beforeNodes.filterNot { it.currentMessage.isContextCheckpoint || it.currentMessage.isCancelledUnsent }
    private val afterNonCheckpoint = nodes.filterNot { it.currentMessage.isContextCheckpoint || it.currentMessage.isCancelledUnsent }
    private val omittedId = beforeNonCheckpoint.lastOrNull()?.takeIf { omitLastQuestion && it.role == MessageRole.USER }?.id
    private val beforeTimeline = if (omittedId != null) beforeNonCheckpoint.dropLast(1) else beforeNonCheckpoint
    private val timeline = if (omittedId != null && afterNonCheckpoint.lastOrNull()?.id == omittedId) {
        afterNonCheckpoint.dropLast(1)
    } else afterNonCheckpoint

    val deletedNodeIds: Set<Uuid> =
        beforeTimeline.mapTo(linkedSetOf()) { it.id } - timeline.mapTo(hashSetOf()) { it.id }

    val sameLayout: Boolean = beforeTimeline.map { it.id } == timeline.map { it.id }

    val isDeletionOnly: Boolean = deletedNodeIds.isNotEmpty() && run {
        var pos = 0
        timeline.all { node ->
            while (pos < beforeTimeline.size && beforeTimeline[pos].id != node.id) pos++
            pos < beforeTimeline.size && run { pos++; true }
        }
    }

    val compatibleLayout: Boolean = sameLayout || isDeletionOnly

    private fun changed(node: MessageNode): Boolean {
        val next = afterById[node.id]?.currentMessage ?: return true
        return node.currentMessage.id != next.id || !node.currentMessage.sameAgyBody(next)
    }

    private val changedCheckpoint = checkpoint?.id != beforeCheckpoint?.id || beforeCheckpoint?.let(::changed) == true
    val changedBehindCheckpoint = nodes.take(checkpointEnd).any {
        !it.currentMessage.isContextCheckpoint && old[it.id]?.let(::changed) != false
    } || beforeNodes.take(beforeCheckpointEnd).any {
        !it.currentMessage.isContextCheckpoint && it.id in deletedNodeIds && !changedCheckpoint &&
            checkpoint?.currentMessage?.adoptedSummary != true
    }
    val changedVersion = changedCheckpoint || !sameLayout || beforeTimeline.any(::changed)
    val changedBody = changedCheckpoint || !sameLayout || timeline.any { node ->
        old[node.id]?.currentMessage?.sameAgyBody(node.currentMessage) != true
    }
    private val positions = beforeTimeline.withIndex().associate { it.value.id.toString() to it.index }
    private val carriedByQuestion = buildMap<String, List<String>> {
        for ((host, group) in before.cliSession?.agyCarriedByQuestion.orEmpty()) {
            val kept = group.filter { it in positions }
            if (host in positions) put(host, kept)
            else if (kept.isNotEmpty()) put(kept.last(), kept.dropLast(1))
        }
    }
    private val carriedNodeIds = carriedByQuestion.values.flatten().toSet()
    private val carriedMsgIds = before.cliSession?.agyCarried.orEmpty() + before.cliSession?.agyPartlyCarried.orEmpty()
    private fun isCarried(node: MessageNode): Boolean {
        val id = node.id.toString()
        return id in carriedNodeIds || id !in carriedByQuestion && node.messages.any { it.id.toString() in carriedMsgIds }
    }
    private val beforeQuestions = beforeTimeline.indices.filter {
        beforeTimeline[it].role == MessageRole.USER &&
            (beforeTimeline[it].currentMessage.cliHistoryStatus != "unsent" || beforeTimeline[it].id.toString() in carriedByQuestion) &&
            !beforeTimeline[it].currentMessage.isCancelledUnsent &&
            !isCarried(beforeTimeline[it])
    }
    private val firstNative = before.cliSession?.agyFirstNode
    private val restrictedPrefix = before.cliSession?.hasRestrictedAgyHistory == true
    private val copies = before.cliSession?.agyHistoryCopies.orEmpty()
    private val earlierBoundary = beforeNodes.let { all ->
        val boundary = all.indices.lastOrNull { index ->
            all[index].currentMessage.activeCheckpoint || (index > 0 &&
                all[index].role == MessageRole.ASSISTANT && all[index - 1].role == MessageRole.ASSISTANT)
        } ?: -1
        all.drop(boundary + 1).firstOrNull { it.role == MessageRole.USER && !it.currentMessage.isCancelledUnsent }?.id
    }

    val selected = after.copy(messageNodes = nodes).activeHistory().let { active ->
        if (omittedId != null && afterNonCheckpoint.lastOrNull()?.id == omittedId) active.dropLast(1) else active
    }

    private val beforeTranscriptNumbers by lazy {
        val beforeActive = before.copy(messageNodes = beforeNodes).activeHistory().let { active ->
            if (omittedId != null) active.dropLast(1) else active
        }
        CliPrompts.transcript(beforeActive).associate { it.messageId to it.number }
    }

    private val transcriptNumbers by lazy { CliPrompts.transcript(selected).associate { it.messageId to it.number } }

    val selectionHash: String by lazy { selectionDigest(nodes.filterNot { it.id == omittedId }, after.cliSession) }

    private fun firstTurn(turns: Int): Int {
        if (turns == 0 && beforeQuestions.isEmpty()) return 0
        require(turns > 0 && beforeQuestions.size >= turns)
        val explicit = firstNative?.let { id -> beforeQuestions.indexOfFirst { beforeTimeline[it].id.toString() == id } }
            ?.takeIf { it >= 0 && beforeQuestions.size - it == turns }
        if (explicit != null) return explicit
        if (turns == beforeQuestions.size) return 0
        val boundary = beforeQuestions.indexOfFirst { beforeTimeline[it].id == earlierBoundary }
        if (boundary >= 0 && beforeQuestions.size - boundary == turns) return boundary
        return beforeQuestions.size - turns
    }

    fun turnsBefore(question: Uuid, turns: Int): Int {
        val first = firstTurn(turns)
        val target = beforeQuestions.indexOfFirst { beforeTimeline[it].currentMessage.id == question }
        require(first >= 0 && target >= first)
        return target - first
    }

    /** A cancelled question has no native turn of its own, so count the native questions kept before it. */
    fun turnsIn(keptNodeIds: Set<String>, turns: Int): Int =
        beforeQuestions.drop(firstTurn(turns)).count { beforeTimeline[it].id.toString() in keptNodeIds }

    fun forkRows(
        turns: Int,
        keptNodeIds: Set<Uuid>,
        cut: HistoryRef,
        selection: Selection,
        earlier: (List<UIMessage>) -> String,
    ): ForkRows {
        val source = before.messageNodes.takeWhile { it.id in keptNodeIds }
        val sourceIds = source.mapTo(hashSetOf()) { it.id }
        require(cut.nodeId in keptNodeIds && before.messageNodes.none { it.id in keptNodeIds && it.id !in sourceIds })
        val clickedByMessage = selection.original.messageNodes.associateBy { it.currentMessage.id }
        require(cut.messageId in clickedByMessage)
        // The child owns new node IDs. Match by the unique saved version, never by projected position or text.
        val parents = mutableMapOf<Uuid, Uuid>()
        val clicked = source.map { node ->
            val version = node.messages.single { it.id in clickedByMessage }
            require(parents.put(version.id, node.id) == null)
            resolveVersion(node, HistoryRef(node.id, version.id))
        }
        if (cut.nodeId in sourceIds) require(parents[cut.messageId] == cut.nodeId)
        val offset = firstTurn(turns)
        val keepTurns = beforeQuestions.drop(offset).takeWhile { position ->
            val host = beforeTimeline[position]
            host.id in sourceIds && host.id != cut.nodeId
        }.size
        val allowed = selection.original.permittedHistory()
        val prefix = selection.native.messageNodes.mapNotNull { node ->
            if (allowed != null && node.currentMessage.id !in allowed) return@mapNotNull null
            node.copy(id = parents.getValue(node.currentMessage.id))
        }
        // A copied attachment loses its workspace reference. Compare a detached source slot only
        // after matching the saved version, position, kind and digest to the child's copy.
        val documents = mutableMapOf<MediaSlot, String>()
        val comparable = before.copy(messageNodes = before.messageNodes.mapIndexed { index, node ->
            if (index >= clicked.size || node.role != MessageRole.USER) return@mapIndexed node
            val child = clickedByMessage.getValue(clicked[index].currentMessage.id)
            node.copy(messages = node.messages.map { version ->
                if (version.id != node.currentMessage.id && version.id != child.currentMessage.id ||
                    version.parts.none { it.workspacePath != null }
                ) return@map version
                val copy = child.messages.single { it.id == version.id }
                version.copy(parts = version.parts.mapIndexed slots@{ slot, part ->
                    if (part.workspacePath == null || part !is UIMessagePart.Image && part !is UIMessagePart.Audio &&
                        part !is UIMessagePart.Document
                    ) {
                        return@slots part
                    }
                    val duplicate = copy.parts[slot]
                    if (part == duplicate) return@slots part
                    val digest = requireNotNull(part.agyFileDigest)
                    require(duplicate.workspacePath == null && duplicate.agyFileDigest == digest &&
                        part.identifiedFile(digest, requireNotNull(duplicate.agyFileUrl)) == duplicate)
                    if (part is UIMessagePart.Document) documents[part.documentSlot(node.id, digest)] = part.fileName
                    duplicate
                })
            })
        })
        val layout = AgyHistoryEdit(comparable, before.copy(messageNodes = prefix), omitLastQuestion = false)
        val history = selection.history.filter { allowed == null || it.id in allowed }
        val start = layout.nativeStart(turns, history.count { !it.isContextCheckpoint })
        val visible = history.mapTo(hashSetOf()) { it.id }
        val entries = layout.nativeRows(turns, history.firstOrNull()?.adoptedSummary == true, start) { previous ->
            val kept = previous.filter { it.id in visible }
            if (kept.isEmpty()) "" else earlier(kept)
        }
        val count = entries.count { (it.turnIndex ?: -1) < keepTurns }
        // The private, unfiltered child copy also ends at the click and must use the clicked versions.
        val changed = clicked.indices.any { clicked[it] !== source[it] } ||
            beforeTimeline.dropWhile { it.id in sourceIds }.firstOrNull()?.role == MessageRole.ASSISTANT
        val rows = if (!changed) entries else {
            val raw = AgyHistoryEdit(before, before.copy(messageNodes = clicked).withoutProjectHistory(), omitLastQuestion = false)
                .nativeRows(turns, false, earlier = earlier)
            entries.mapIndexed { index, entry ->
                val replacement = raw[index]
                if (index < count && replacement.selectionChanged) entry.copy(forkOriginal = replacement) else entry
            }
        }
        require(start <= count)
        val checked = if (documents.isEmpty()) rows else rows.map { entry ->
            val selected = entry.restoreMedia ?: entry.media
            val names = buildMap {
                for ((i, slot) in selected.withIndex()) {
                    if (slot.kind != "document" || entry.retainedMedia?.contains(i) == false) continue
                    documents[slot]?.let { put(i, it) }
                }
            }
            if (names.isEmpty()) entry else entry.copy(detachedDocuments = names)
        }
        return ForkRows(checked, keepTurns, start, selection.awaiting.map { it.id })
    }

    private fun fixed(message: UIMessage) = message.parts.filterNot {
        it is UIMessagePart.Text || it is UIMessagePart.Reasoning
    }

    private fun UIMessagePart.Document.documentSlot(node: Uuid, digest: String) =
        MediaSlot(node, "document", digest, CliPrompts.hash(JsonInstant.encodeToString(listOf(fileName, mime))))

    private fun retainedMedia(group: List<Int>): List<Int>? = buildList {
        var offset = 0
        for (position in group) {
            val node = beforeTimeline[position]
            val from = fixed(node.currentMessage)
            val to = afterById[node.id]?.currentMessage?.let(::fixed).orEmpty()
            require(from.all { it.agyFileUrl != null })
            if (to.size > from.size) return null
            var first = 0
            for ((index, item) in to.withIndex()) {
                val possible = first..(from.size - (to.size - index))
                // A live edit keeps the exact part. After reload never guess between duplicate media.
                val ordinal = possible.singleOrNull { from[it] === item }
                    ?: possible.singleOrNull { from[it] == item }
                    ?: possible.singleOrNull { from[it].sameAgyPart(item) } ?: return null
                add(offset + ordinal)
                first = ordinal + 1
            }
            offset += from.size
        }
    }

    private fun entry(position: Int, turnIndex: Int?): Entry {
        val beforeNode = beforeTimeline[position]
        val original = beforeNode.currentMessage
        if (original.role == MessageRole.USER && (original.parts.any { it.agyFileUrl != null } ||
                afterById[beforeNode.id]?.currentMessage?.parts?.any { it.agyFileUrl != null } == true)
        ) {
            return userGroupEntry(listOf(position), turnIndex)
        }
        val currentNode = afterById[beforeNode.id]
        fun UIMessagePart.toolId() = when (this) {
            is UIMessagePart.Tool -> toolCallId
            is UIMessagePart.ServerTool -> toolCallId
            else -> null
        }
        val other = fixed(original)
        val tools = other.mapNotNull { it.toolId() }
        if (currentNode == null) {
            return Entry(
                assistant = original.role == MessageRole.ASSISTANT,
                before = original.agyRevisionText().orEmpty(),
                after = original.agyRevisionText().orEmpty(),
                selectionChanged = true,
                mixed = other.isNotEmpty(),
                interrupted = original.stopReason != null || original.cliHistoryStatus == "uncertain",
                stoppedByUser = original.stopped != null,
                stoppedAfter = original.stopReason != null || original.cliHistoryStatus == "uncertain",
                transcriptNumber = beforeTranscriptNumbers[original.id],
                originalTextParts = if (original.role == MessageRole.USER && other.isNotEmpty()) {
                    original.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
                } else emptyList(),
                historyCopy = copies[beforeNode.id.toString()],
                deleted = true,
                turnIndex = turnIndex,
                originalToolIds = tools,
            )
        }
        val current = currentNode.currentMessage
        val changed = changed(beforeNode)
        val from = original.agyRevisionText().orEmpty()
        val remaining = fixed(current)
        val removed = tools.toSet() - remaining.mapNotNull { it.toolId() }.toSet()
        val outputChanges = mutableMapOf<String, Pair<String, String>>()
        val to = when {
            !changed -> from
            current.stopped != null -> current.agyRevisionText().orEmpty()
            removed.isEmpty() -> current.agyRevisionText().orEmpty()
            else -> {
                // Removing the last tool does not turn the prose before it into a second copy of the answer.
                val prefix = original.parts.take(original.bodyStart()).filterIsInstance<UIMessagePart.Text>()
                val text = current.parts.filterIsInstance<UIMessagePart.Text>()
                require(text.take(prefix.size) == prefix)
                text.drop(prefix.size).joinToString("") { it.text }
            }
        }
        if (changed) {
            val retained = other.filterNot { it.toolId() in removed }
            require(original.role == current.role && retained.size == remaining.size)
            for ((index, part) in retained.withIndex()) {
                val next = remaining[index]
                // projectTools can mark the next surviving call as the start of a batch.
                if (part is UIMessagePart.Tool && next is UIMessagePart.Tool) {
                    require(part.toolCallId == next.toolCallId && part.toolName == next.toolName &&
                        part.input == next.input && part.approvalState == next.approvalState &&
                        (part.review?.matchesApprovalTarget(next.review) ?: (next.review == null)) &&
                        part.issuedWorkspaceIdentity?.workspaceId == next.issuedWorkspaceIdentity?.workspaceId)
                    if (part.output != next.output) {
                        fun output(tool: UIMessagePart.Tool) =
                            tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                        require(part.output.filterNot { it is UIMessagePart.Text }.sameAgyParts(
                            next.output.filterNot { it is UIMessagePart.Text },
                        ))
                        outputChanges[part.toolCallId] = output(part) to output(next)
                    }
                } else require(part.sameAgyPart(next))
            }
        }
        return Entry(
            assistant = current.role == MessageRole.ASSISTANT,
            before = from,
            after = to,
            selectionChanged = changed,
            mixed = other.isNotEmpty(),
            interrupted = original.stopReason != null || original.cliHistoryStatus == "uncertain",
            stoppedByUser = original.stopped != null,
            stoppedAfter = current.stopReason != null || current.cliHistoryStatus == "uncertain",
            transcriptNumber = if (changed) transcriptNumbers[current.id] else null,
            textParts = if (changed && current.role == MessageRole.USER) {
                current.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
            } else emptyList(),
            originalTextParts = if (original.role == MessageRole.USER && other.isNotEmpty()) {
                original.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
            } else emptyList(),
            historyCopy = copies[beforeNode.id.toString()],
            deleted = false,
            turnIndex = turnIndex,
            originalToolIds = tools,
            removedToolIds = removed,
            toolOutputChanges = outputChanges,
        )
    }

    private fun carriedPositionsFor(turnIndex: Int): List<Int> {
        val questionPos = beforeQuestions[turnIndex]
        val hostNodeId = beforeTimeline[questionPos].id.toString()
        val explicit = carriedByQuestion[hostNodeId]
        if (explicit != null) {
            return explicit.mapNotNull { cid ->
                positions[cid]?.takeIf { it < questionPos && beforeTimeline[it].role == MessageRole.USER }
            }
        }
        val prevTurnEnd = if (turnIndex > 0) beforeQuestions[turnIndex - 1] + 1 else 0
        return (prevTurnEnd until questionPos).filter { pos ->
            val node = beforeTimeline[pos]
            node.role == MessageRole.USER &&
                !node.currentMessage.isCancelledUnsent &&
                isCarried(node)
        }
    }

    private fun userGroupEntry(groupPositions: List<Int>, nativeTurn: Int?): Entry {
        val hostNode = beforeTimeline[groupPositions.last()]
        val beforeMsgs = groupPositions.map { beforeTimeline[it].currentMessage }
        val afterMsgs = groupPositions.mapNotNull { pos -> afterById[beforeTimeline[pos].id]?.currentMessage }
        fun joinGroup(msgs: List<UIMessage>): String = buildString {
            for (i in msgs.indices) {
                append(msgs[i].agyBodyParts().joinToString(""))
                if (i < msgs.lastIndex) append("\n\n")
            }
        }
        fun groupTextGaps(msgs: List<UIMessage>): List<String> {
            val gaps = mutableListOf(StringBuilder())
            for ((idx, msg) in msgs.withIndex()) {
                for (part in msg.parts) when (part) {
                    is UIMessagePart.Reasoning -> continue
                    is UIMessagePart.Text -> gaps.last().append(part.text)
                    else -> gaps.add(StringBuilder())
                }
                if (idx < msgs.lastIndex) gaps.last().append("\n\n")
            }
            return gaps.map { it.toString() }
        }
        val fixedBefore = beforeMsgs.flatMap(::fixed)
        val from = joinGroup(beforeMsgs)
        if (afterMsgs.isEmpty()) {
            return Entry(
                assistant = false,
                before = from,
                after = from,
                selectionChanged = true,
                mixed = fixedBefore.isNotEmpty(),
                interrupted = hostNode.currentMessage.stopReason != null || hostNode.currentMessage.cliHistoryStatus == "uncertain",
                stoppedAfter = hostNode.currentMessage.stopReason != null || hostNode.currentMessage.cliHistoryStatus == "uncertain",
                transcriptNumber = beforeTranscriptNumbers[hostNode.currentMessage.id],
                originalTextParts = if (fixedBefore.isNotEmpty()) groupTextGaps(beforeMsgs) else emptyList(),
                historyCopy = copies[hostNode.id.toString()],
                deleted = true,
                turnIndex = nativeTurn,
            )
        }
        val changed = groupPositions.any { changed(beforeTimeline[it]) }
        val fixedAfter = afterMsgs.flatMap(::fixed)
        val to = if (changed) joinGroup(afterMsgs) else from
        fun slots(nodes: List<MessageNode>): List<MediaSlot> = buildList {
            for (node in nodes) for (part in fixed(node.currentMessage)) {
                val digest = part.agyFileDigest ?: return emptyList()
                add(when (part) {
                    is UIMessagePart.Image -> MediaSlot(node.id, "image", digest)
                    is UIMessagePart.Audio -> MediaSlot(node.id, "audio", digest)
                    is UIMessagePart.Document -> part.documentSlot(node.id, digest)
                    is UIMessagePart.Video -> MediaSlot(node.id, "video", digest, CliPrompts.hash(part.workspacePath ?: part.url))
                    else -> continue
                })
            }
        }
        val sources = groupPositions.map(beforeTimeline::get)
        val media = slots(sources)
        val mediaChanged = !fixedBefore.sameAgyParts(fixedAfter)
        val retainedMedia = if (mediaChanged) retainedMedia(groupPositions) else null
        val restoreMedia = if (!mediaChanged || retainedMedia != null) null else {
            val targets = sources.mapNotNull { node ->
                val target = afterById[node.id] ?: return@mapNotNull null
                val version = target.currentMessage
                val saved = node.messages.single { it.id == version.id }
                require(saved.role == MessageRole.USER && fixed(saved).sameAgyParts(fixed(version)))
                target
            }
            val selected = slots(targets)
            require(changed && media.size == fixedBefore.size && selected.size == fixedAfter.size && selected.isNotEmpty())
            selected
        }
        val survivingHost = afterById[hostNode.id]?.currentMessage ?: afterMsgs.last()
        return Entry(
            assistant = false,
            before = from,
            after = to,
            selectionChanged = changed,
            mixed = fixedBefore.isNotEmpty(),
            interrupted = hostNode.currentMessage.stopReason != null || hostNode.currentMessage.cliHistoryStatus == "uncertain",
            stoppedAfter = survivingHost.stopReason != null || survivingHost.cliHistoryStatus == "uncertain",
            transcriptNumber = if (changed) transcriptNumbers[survivingHost.id] else null,
            textParts = if (changed && (fixedBefore.isNotEmpty() || restoreMedia != null)) groupTextGaps(afterMsgs) else emptyList(),
            originalTextParts = if (fixedBefore.isNotEmpty() || restoreMedia != null) groupTextGaps(beforeMsgs) else emptyList(),
            historyCopy = copies[hostNode.id.toString()],
            deleted = false,
            turnIndex = nativeTurn,
            retainedMedia = retainedMedia,
            media = media,
            restoreMedia = restoreMedia,
        )
    }

    private fun answers(turn: Int): List<Int> {
        val end = beforeQuestions.getOrNull(turn + 1) ?: beforeTimeline.size
        return (beforeQuestions[turn] + 1 until end).filter { beforeTimeline[it].role == MessageRole.ASSISTANT }
    }

    fun nativeRows(
        turns: Int,
        includeEarlier: Boolean,
        start: Int = 0,
        earlier: (List<UIMessage>) -> String,
    ): List<Entry> {
        if (turns == 0 && beforeQuestions.isEmpty() && beforeTimeline.all { it.role == MessageRole.ASSISTANT }) {
            return beforeTimeline.indices.map { entry(it, -1) }
        }
        val offset = firstTurn(turns)
        val first = beforeQuestions[offset]
        val firstGroupStart = carriedPositionsFor(offset).minOrNull() ?: first
        val includeLeading = offset == 0 && firstGroupStart > 0 && beforeTimeline.take(firstGroupStart).all { it.role == MessageRole.ASSISTANT }
        val groupedUserPositions = mutableSetOf<Int>()
        var expectedGroupedMutations = 0
        val target = buildList {
            if (includeLeading) {
                for (i in 0 until firstGroupStart) add(entry(i, -1))
            }
            for (turn in offset until beforeQuestions.size) {
                val nativeTurn = turn - offset
                val questionPos = beforeQuestions[turn]
                val carried = carriedPositionsFor(turn)
                val group = carried + questionPos
                groupedUserPositions.addAll(group)
                if (group.any { changed(beforeTimeline[it]) }) expectedGroupedMutations++
                val userEntry = if (carried.isEmpty()) entry(questionPos, nativeTurn) else userGroupEntry(group, nativeTurn)
                add(userEntry)
                val turnAnswers = answers(turn)
                if (turnAnswers.isEmpty()) {
                    add(Entry(true, "", interrupted = true, turnIndex = nativeTurn, deleted = userEntry.deleted))
                } else {
                    for (ans in turnAnswers) add(entry(ans, nativeTurn))
                }
            }
        }
        val nativeStartPos = if (includeLeading) 0 else minOf(first, firstGroupStart)
        val otherMutations = (nativeStartPos until beforeTimeline.size).count { pos ->
            if (pos in groupedUserPositions) return@count false
            changed(beforeTimeline[pos])
        }
        require(target.count { it.selectionChanged } == expectedGroupedMutations + otherMutations)
        val changedPrefix = (0 until nativeStartPos).firstOrNull { changed(beforeTimeline[it]) }
        val replaceSummary = checkpoint?.currentMessage?.adoptedSummary == true &&
            beforeNodes.take(beforeCheckpointEnd).any { it.id in deletedNodeIds }
        if (changedPrefix == null && !includeEarlier && !changedCheckpoint && !replaceSummary) return target
        val hostIndex = (start until target.size).firstOrNull { !target[it].assistant && !target[it].deleted }
            ?: return target
        val nativeIds = beforeTimeline.drop(nativeStartPos).mapNotNullTo(hashSetOf()) { afterById[it.id]?.currentMessage?.id }
        val prefix = selected.takeWhile { it.id !in nativeIds }.let { previous ->
            if (!restrictedPrefix || previous.isEmpty()) previous else {
                val allowed = nodes.dropWhile { it.id.toString() != firstNative }.mapTo(hashSetOf()) { it.currentMessage.id }
                previous.filter { it.id in allowed }
            }
        }
        val host = target[hostIndex]
        if (prefix.isEmpty() && host.historyCopy == null && changedPrefix == null) return target
        return target.toMutableList().apply {
            this[hostIndex] = host.copy(
                earlier = if (prefix.isEmpty()) "" else earlier(prefix),
                selectionChanged = true,
                earlierChange = changedPrefix?.let { entry(it, -1) },
            )
        }
    }

    fun nativeStart(turns: Int, selectedCount: Int): Int {
        val start = when {
            selectedCount >= selected.count { !it.isContextCheckpoint } -> 0
            selectedCount == 0 -> beforeTimeline.size
            else -> positions.getValue(timeline[timeline.size - selectedCount].id.toString())
        }
        if (turns == 0 && beforeQuestions.isEmpty()) {
            return beforeTimeline.indices.count { it < start }
        }
        val offset = firstTurn(turns)
        val first = beforeQuestions[offset]
        val firstGroupStart = carriedPositionsFor(offset).minOrNull() ?: first
        var dropped = 0
        if (offset == 0 && firstGroupStart > 0 && beforeTimeline.take(firstGroupStart).all { it.role == MessageRole.ASSISTANT }) {
            for (i in 0 until firstGroupStart) {
                if (i >= start) return dropped
                dropped++
            }
        }
        for (turn in offset until beforeQuestions.size) {
            if (beforeQuestions[turn] >= start) break
            dropped++
            val turnAnswers = answers(turn)
            if (turnAnswers.isEmpty()) {
                if (beforeQuestions[turn] < start) dropped++
            } else {
                for (ans in turnAnswers) {
                    if (ans >= start) return dropped
                    dropped++
                }
            }
        }
        return dropped
    }
}

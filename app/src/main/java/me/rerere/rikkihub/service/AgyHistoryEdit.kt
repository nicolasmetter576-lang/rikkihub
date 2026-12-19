package me.rerere.rikkihub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.board.CompanionRevision
import me.rerere.rikkihub.data.ai.transformers.withoutMessageRecord
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Entry
import me.rerere.rikkihub.data.cli.CliInput
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import kotlin.uuid.Uuid
import java.io.File
import java.security.MessageDigest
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

internal fun ConversationCliSession.awaitingHistory(message: UIMessage): Boolean =
    message.cliHistoryStatus == "unsent" && message.id.toString() !in agyCarried && message.id.toString() !in agyPartlyCarried

internal fun Conversation.withoutPendingHistory(): Conversation {
    val cli = cliSession ?: return this
    val kept = messageNodes.filterNot { cli.awaitingHistory(it.currentMessage) }
    return if (kept.size == messageNodes.size) this else copy(messageNodes = kept)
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
    if (cliSession?.agentId != me.rerere.rikkihub.data.cli.CliAgent.AGY) return emptySet()
    val question = agyQuestion(message) ?: return emptySet()
    val excluded = ContextJournal.policy(id).excluded
    return getMessageNodeByMessageId(question.id)?.messages.orEmpty().map { it.id.toString() }.intersect(excluded)
}

internal fun Conversation.agyQuestion(message: UIMessage): UIMessage? {
    val nodes = messageNodes.withoutLocalCommands()
    val index = nodes.indexOfFirst { it.currentMessage.id == message.id }
    if (index < 0 || message.isContextCheckpoint) return null
    val owner = cliSession?.agyQuestionByAnswer?.get(nodes[index].id.toString())
    val question = when {
        message.role == MessageRole.USER -> index
        owner != null -> nodes.indexOfFirst { it.id.toString() == owner }
        else -> index - 1
    }
    return nodes.getOrNull(question)?.currentMessage?.takeIf { it.role == MessageRole.USER && !it.isContextCheckpoint }
}

internal fun Conversation.agyFollowing(question: UIMessage): List<Uuid> {
    val nodes = messageNodes.withoutLocalCommands()
    val start = nodes.indexOfFirst { it.currentMessage.id == question.id } + 1
    val direct = nodes.getOrNull(start)?.currentMessage
    val skip = if (direct?.role == MessageRole.ASSISTANT && agyQuestion(direct)?.id == question.id) 1 else 0
    return nodes.drop(start + skip).map { it.currentMessage.id }
}

private fun UIMessage.bodyStart(): Int =
    if (role == MessageRole.ASSISTANT) parts.indexOfLast { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool } + 1 else 0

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
    if (cliSession?.agentId != me.rerere.rikkihub.data.cli.CliAgent.AGY) {
        return affectedCheckpointsForMessage(messageNodes, messageId)
    }
    val index = messageNodes.indexOfFirst { it.currentMessage.id == messageId }
    if (index < 0 || isAgyLocalCommand(messageId)) return emptyList()
    val current = messageNodes[index].currentMessage
    if (current.isContextCheckpoint || replacement != null &&
        current.role == replacement.role && current.parts.sameAgyParts(replacement.parts) &&
        current.stopReason == replacement.stopReason && current.cliHistoryStatus == replacement.cliHistoryStatus
    ) return emptyList()
    return dependentSummaries(index)
}

internal fun List<MessageNode>.summarySource(index: Int): String {
    val summary = this[index].currentMessage
    val meta = summary.checkpointMeta
    val before = subList(0, index)
    val prior = before.indexOfLast { it.currentMessage.activeCheckpoint }
    val start = meta?.rangeStartNodeId?.let { id -> before.indexOfFirst { it.id == id }.takeIf { it >= 0 } }
        ?: if (meta?.fromOriginal == true) 0 else prior + 1
    val end = meta?.rangeEndNodeId?.let { id -> before.indexOfFirst { it.id == id }.takeIf { it >= 0 } } ?: index - 1
    val messages = before.filterIndexed { i, node ->
        if (node.currentMessage.isContextCheckpoint) i == prior && meta?.fromOriginal != true
        else i in start..end
    }.withoutLocalCommands().map { it.currentMessage }
    return CliPrompts.historyFingerprint(messages)
}

internal fun Conversation.markDependentSummaries(nodeIndex: Int): Conversation {
    val affected = dependentSummaries(nodeIndex).mapTo(HashSet()) { it.id }
    if (affected.isEmpty()) return this
    return copy(messageNodes = messageNodes.map { node ->
        if (node.id !in affected) node else node.copy(messages = node.messages.mapIndexed { i, message ->
            if (i == node.selectIndex) message.copy(cliHistoryStatus = "stale") else message
        })
    })
}

internal fun UIMessage.agyBodyParts() =
    parts.drop(bodyStart()).filterIsInstance<UIMessagePart.Text>().map { it.text }

internal fun UIMessage.agyRevisionText(): String? {
    if (isSynthetic || isContextCheckpoint || role != MessageRole.USER && role != MessageRole.ASSISTANT) return null
    return agyBodyParts().joinToString("")
        .takeIf { it.isNotBlank() }
}

/** The editor owns only the final prose. Attachments and completed actions come from the saved version. */
internal fun UIMessage.withAgyBody(body: String, fragments: List<String> = emptyList()): List<UIMessagePart> {
    val unchanged = if (fragments.isEmpty()) body == agyRevisionText() else fragments == agyBodyParts()
    if (unchanged) return parts.filterNot { it is UIMessagePart.Reasoning }
    val start = bodyStart()
    var slot = 0
    return buildList {
        for ((index, part) in parts.withIndex()) {
            when {
                part is UIMessagePart.Reasoning -> continue
                index < start || part !is UIMessagePart.Text -> add(part)
                fragments.isNotEmpty() -> add(UIMessagePart.Text(fragments[slot++]))
                slot++ == 0 -> add(UIMessagePart.Text(body))
            }
        }
    }
}

internal fun Conversation.editAgyText(messageId: Uuid, text: String, fragments: List<String> = emptyList()): Conversation {
    val node = checkNotNull(getMessageNodeByMessageId(messageId))
    val original = node.currentMessage
    require(original.id == messageId && original.agyRevisionText() != null && text.isNotBlank())
    require(!isAgyLocalCommand(messageId) && CompanionRevision.of(original)?.complete != false)
    val (versions, _) = applyEditedMessageNodes(messageNodes, messageId, original.withAgyBody(text, fragments), isCli = false)
    val updated = versions.map {
        if (it.id != node.id) it else {
            val replacement = it.currentMessage.copy(
                parts = it.currentMessage.parts.withoutMessageRecord(CompanionRevision.KEY),
                literalInput = original.literalInput || original.role == MessageRole.USER && CliInput.hasCommandHead(text),
                chatModelOverrideId = original.chatModelOverrideId,
                cliToolScope = original.cliToolScope,
                cliHistoryStatus = original.cliHistoryStatus?.takeIf { original.role == MessageRole.USER },
            )
            it.copy(messages = node.messages + replacement)
        }
    }
    return copy(messageNodes = updated)
}

/** Native history has no rows for local terminal commands. An interrupted question may lack its answer row in Room. */
internal class AgyHistoryEdit(
    before: Conversation,
    after: Conversation,
    omitLastQuestion: Boolean,
) {
    private val nodes = after.messageNodes.withoutLocalCommands()
    private val old = before.messageNodes.associateBy { it.id }
    private val checkpointEnd = nodes.indexOfLast { it.currentMessage.isContextCheckpoint } + 1
    // A native compaction retains the earlier steps under the same session ID.
    // Only the model-facing selection starts at the latest Room checkpoint.
    private val timeline = nodes.filterNot { it.currentMessage.isContextCheckpoint }
        .let { if (omitLastQuestion) it.dropLast(1) else it }
    val changedBehindCheckpoint = nodes.take(checkpointEnd).any {
        !it.currentMessage.isContextCheckpoint && old[it.id]?.currentMessage?.id != it.currentMessage.id
    }
    val changedVersion = timeline.any { old[it.id]?.currentMessage?.id != it.currentMessage.id }
    val changedBody = timeline.any {
        val previous = old[it.id]?.currentMessage ?: return@any true
        previous.id != it.currentMessage.id && (!previous.parts.sameAgyParts(it.currentMessage.parts) || previous.agyRevisionText() != it.currentMessage.agyRevisionText() ||
            previous.stopReason != it.currentMessage.stopReason || previous.cliHistoryStatus != it.currentMessage.cliHistoryStatus)
    }
    private val questions = timeline.indices.filter {
        timeline[it].role == MessageRole.USER && timeline[it].currentMessage.cliHistoryStatus != "unsent"
    }
    private val firstNative = before.cliSession?.agyFirstNode
    private val copies = before.cliSession?.agyHistoryCopies.orEmpty()
    private val owners = before.cliSession?.agyQuestionByAnswer.orEmpty()
    private val earlierBoundary = before.messageNodes.withoutLocalCommands().let { all ->
        val boundary = all.indices.lastOrNull { index ->
            all[index].currentMessage.activeCheckpoint || (index > 0 &&
                all[index].role == MessageRole.ASSISTANT && all[index - 1].role == MessageRole.ASSISTANT)
        } ?: -1
        all.drop(boundary + 1).firstOrNull { it.role == MessageRole.USER }?.id
    }

    private fun firstTurn(turns: Int): Int {
        val start = when {
            firstNative != null -> questions.indexOfFirst { timeline[it].id.toString() == firstNative }
            turns == questions.size -> 0
            else -> questions.indexOfFirst { timeline[it].id == earlierBoundary }
        }
        require(start >= 0 && turns > 0 && questions.size - start == turns)
        return start
    }
    fun turnsBefore(question: Uuid, turns: Int): Int {
        val first = firstTurn(turns)
        val target = questions.indexOfFirst { timeline[it].currentMessage.id == question }
        require(first >= 0 && target >= first)
        return target - first
    }

    val sameLayout = before.messageNodes.withoutLocalCommands().filterNot { it.currentMessage.isContextCheckpoint }.map { it.id } ==
        nodes.filterNot { it.currentMessage.isContextCheckpoint }.map { it.id }
    val selected = after.copy(messageNodes = nodes).activeHistory().let { if (omitLastQuestion) it.dropLast(1) else it }

    private fun entry(position: Int): Entry {
        val node = timeline[position]
        val original = old.getValue(node.id).currentMessage
        val current = node.currentMessage
        val changed = original.id != current.id
        val from = original.agyRevisionText().orEmpty()
        val to = if (changed) current.agyRevisionText().orEmpty() else from
        fun fixed(message: UIMessage) = message.parts.filterNot { it is UIMessagePart.Text || it is UIMessagePart.Reasoning }
        val other = fixed(original)
        if (changed) {
            require(original.role == current.role && from.isNotEmpty() && to.isNotEmpty() && other.sameAgyParts(fixed(current)))
        }
        return Entry(
            current.role == MessageRole.ASSISTANT, from, to, changed, mixed = other.isNotEmpty(),
            historyCopy = copies[node.id.toString()],
            interrupted = original.stopReason != null || original.cliHistoryStatus == "uncertain",
            stoppedAfter = current.stopReason != null || current.cliHistoryStatus == "uncertain",
            transcriptNumber = if (changed) CliPrompts.transcript(selected).find { it.messageId == current.id }?.number else null,
            textParts = if (changed && current.role == MessageRole.USER) {
                current.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
            } else emptyList(),
            originalTextParts = if (original.role == MessageRole.USER && other.isNotEmpty()) {
                original.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
            } else emptyList(),
        )
    }

    private fun answer(turn: Int): Int? {
        val end = questions.getOrNull(turn + 1) ?: timeline.size
        return (end - 1 downTo questions[turn] + 1).firstOrNull {
            val owner = owners[timeline[it].id.toString()]
            timeline[it].role == MessageRole.ASSISTANT && (owner == null || owner == timeline[questions[turn]].id.toString())
        }
    }

    fun nativeRows(turns: Int, includeEarlier: Boolean, earlier: (List<UIMessage>) -> String): List<Entry> {
        val offset = firstTurn(turns)
        val first = questions[offset]
        val target = buildList {
            for (turn in offset until questions.size) {
                add(entry(questions[turn]))
                add(answer(turn)?.let(::entry) ?: Entry(true, "", interrupted = true))
            }
        }
        val changed = timeline.drop(first).count { old[it.id]?.currentMessage?.id != it.currentMessage.id }
        require(target.count { it.selectionChanged } == changed)
        val changedPrefix = (0 until first).firstOrNull { index ->
            val node = timeline[index]
            old.getValue(node.id).currentMessage.id != node.currentMessage.id
        }
        if (changedPrefix == null && !includeEarlier) return target
        val prefix = selected.take((selected.size - timeline.size + first).coerceAtLeast(0))
        if (prefix.isEmpty()) return target
        return target.toMutableList().apply {
            this[0] = target.first().copy(earlier = earlier(prefix), selectionChanged = true,
                earlierChange = changedPrefix?.let(::entry))
        }
    }

    fun nativeStart(turns: Int, selectedCount: Int): Int {
        val start = (timeline.size - selectedCount).coerceAtLeast(0)
        var dropped = 0
        for (turn in firstTurn(turns) until questions.size) {
            if (questions[turn] >= start) break
            dropped++
            if ((answer(turn) ?: questions[turn]) < start) dropped++
        }
        return dropped
    }
}

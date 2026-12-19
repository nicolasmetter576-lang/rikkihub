package me.rerere.rikkihub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.board.CompanionRevision
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Entry
import me.rerere.rikkihub.data.cli.CliInput
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.model.Conversation
import kotlin.uuid.Uuid

internal fun Conversation.isAgyLocalCommand(messageId: Uuid): Boolean {
    val index = messageNodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }
    if (index < 0) return false
    val output = if (messageNodes[index].role == MessageRole.USER) index + 1 else index
    val parts = messageNodes.getOrNull(output)?.currentMessage?.parts ?: return false
    return parts.isNotEmpty() && parts.all(AcpParts::isLocalCommand)
}

private fun UIMessage.bodyStart(): Int =
    if (role == MessageRole.ASSISTANT) parts.indexOfLast { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool } + 1 else 0

internal fun UIMessage.agyRevisionText(): String? {
    if (isSynthetic || isContextCheckpoint || role != MessageRole.USER && role != MessageRole.ASSISTANT) return null
    return parts.drop(bodyStart()).filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        .takeIf { it.isNotBlank() }
}

/** The editor owns only the final prose. Attachments and completed actions come from the saved version. */
internal fun UIMessage.withAgyBody(body: String): List<UIMessagePart> {
    if (body == agyRevisionText()) return parts.filterNot { it is UIMessagePart.Reasoning }
    val start = bodyStart()
    var inserted = false
    return buildList {
        for ((index, part) in parts.withIndex()) {
            when {
                part is UIMessagePart.Reasoning -> continue
                index < start || part !is UIMessagePart.Text -> add(part)
                !inserted -> {
                    add(UIMessagePart.Text(body))
                    inserted = true
                }
            }
        }
    }
}

internal fun Conversation.editAgyText(messageId: Uuid, text: String): Conversation {
    val node = checkNotNull(getMessageNodeByMessageId(messageId))
    val original = node.currentMessage
    require(original.id == messageId && original.agyRevisionText() != null && text.isNotBlank())
    require(!isAgyLocalCommand(messageId) && CompanionRevision.of(original) == null)
    val (versions, _) = applyEditedMessageNodes(messageNodes, messageId, original.withAgyBody(text), isCli = false)
    val updated = versions.map {
        if (it.id != node.id) it else {
            val replacement = it.currentMessage.copy(
                literalInput = original.literalInput || original.role == MessageRole.USER && CliInput.hasCommandHead(text),
                chatModelOverrideId = original.chatModelOverrideId,
                cliToolScope = original.cliToolScope,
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
        !it.currentMessage.isContextCheckpoint && old.getValue(it.id).currentMessage.id != it.currentMessage.id
    }
    val changedVersion = timeline.any { old.getValue(it.id).currentMessage.id != it.currentMessage.id }
    val changedBody = timeline.any {
        val previous = old.getValue(it.id).currentMessage
        previous.id != it.currentMessage.id && (previous.agyRevisionText() != it.currentMessage.agyRevisionText() ||
            previous.stopReason != it.currentMessage.stopReason || previous.cliHistoryStatus != it.currentMessage.cliHistoryStatus)
    }
    private val questions = timeline.indices.filter { timeline[it].role == MessageRole.USER }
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
            require(original.role == current.role && from.isNotEmpty() && to.isNotEmpty() && other == fixed(current))
        }
        return Entry(
            current.role == MessageRole.ASSISTANT, from, to, changed, mixed = other.isNotEmpty(),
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
        return (end - 1 downTo questions[turn] + 1).firstOrNull { timeline[it].role == MessageRole.ASSISTANT }
    }

    fun nativeRows(turns: Int, includeEarlier: Boolean, earlier: (List<UIMessage>) -> String): List<Entry> {
        require(turns in 1..questions.size)
        val offset = questions.size - turns
        val first = questions[offset]
        val target = buildList {
            for (turn in offset until questions.size) {
                add(entry(questions[turn]))
                add(answer(turn)?.let(::entry) ?: Entry(true, "", interrupted = true))
            }
        }
        val changed = timeline.drop(first).count { old.getValue(it.id).currentMessage.id != it.currentMessage.id }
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
        for (turn in questions.size - turns until questions.size) {
            if (questions[turn] >= start) break
            dropped++
            if ((answer(turn) ?: questions[turn]) < start) dropped++
        }
        return dropped
    }
}

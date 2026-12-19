package me.rerere.rikkihub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.CompressionConfig
import me.rerere.rikkihub.data.board.BoardAgyHost
import me.rerere.rikkihub.data.board.hasCompleteAgyReply
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AcpRuntimeInfo
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode

internal fun List<MessageNode>.withoutLocalCommands(): List<MessageNode> {
    fun isShell(index: Int): Boolean {
        val parts = getOrNull(index)?.currentMessage?.parts ?: return false
        return parts.isNotEmpty() && parts.all(AcpParts::isLocalCommand)
    }
    return filterIndexed { index, node ->
        !isShell(index) && !(node.currentMessage.role == MessageRole.USER && isShell(index + 1))
    }
}

internal fun Conversation.cliHistoryMessages(): List<UIMessage> =
    when {
        cliSession?.agentId != CliAgent.AGY -> currentMessages
        cliSession.agyRevision == null -> activeHistory()
        else -> copy(messageNodes = messageNodes.withoutLocalCommands()).activeHistory()
    }

/** The last complete exchange stays verbatim. Local terminal cards do not count as an agy turn. */
internal fun Conversation.cliSummaryRange(): List<MessageNode> {
    val first = messageNodes.indexOfLast { it.currentMessage.isContextCheckpoint } + 1
    var start = -1
    var lastComplete = -1
    var priorComplete = -1
    for (i in first until messageNodes.size) {
        val message = messageNodes[i].currentMessage
        when (message.role) {
            MessageRole.USER -> if (start < 0) start = i
            MessageRole.ASSISTANT -> {
                if (message.parts.isNotEmpty() && message.parts.all(AcpParts::isLocalCommand)) {
                    if (start == i - 1) start = -1
                } else if (start >= 0 && message.hasCompleteAgyReply()) {
                    priorComplete = lastComplete
                    lastComplete = start
                    start = -1
                }
            }
            else -> Unit
        }
    }
    if (lastComplete < 0) return emptyList()
    val end = when {
        priorComplete >= 0 -> lastComplete
        start >= 0 -> start
        else -> messageNodes.size
    }
    return messageNodes.subList(first, end)
}

internal fun ConversationCliSession.withLiveChoices(runtime: AcpRuntimeInfo?): ConversationCliSession {
    if (runtime == null) return this
    val values = runtime.configOptions.filter { it.currentValue.isNotBlank() }
    return copy(
        configValues = configValues + values.associate { it.id to it.currentValue },
        modelId = if (values.any { it.category == "model" }) null else runtime.currentModelId ?: modelId,
        modeId = if (values.any { it.category == "mode" }) null else runtime.currentModeId ?: modeId,
    )
}

internal data class CliCompaction(
    val original: Conversation,
    val target: BoardAgyHost.Target,
    val config: CompressionConfig,
    val range: List<MessageNode>,
    val native: Boolean,
    val operationId: String,
    val allowMultiple: Boolean,
    val hasFollowUp: Boolean,
    val projected: Conversation = original,
) {
    val previous = projected.messageNodes.lastOrNull { it.currentMessage.isContextCheckpoint }
    val priorSummary = previous?.currentMessage?.takeUnless { it.isClearContextCheckpoint }?.toText()
    val input = projected.copy(cliSession = target.cli)

    fun matches(current: Conversation): Boolean =
        current.id == original.id && current.revision == original.revision && current.generation == original.generation &&
            current.assistantId == original.assistantId && current.cliSession == original.cliSession &&
            current.workspaceCwd == original.workspaceCwd && current.workspaceCwdScoped == original.workspaceCwdScoped &&
            current.messageNodes.size == original.messageNodes.size &&
            current.messageNodes.indices.all { index ->
                val old = original.messageNodes[index]
                val now = current.messageNodes[index]
                old.id == now.id && old.selectIndex == now.selectIndex &&
                    old.currentMessage.id == now.currentMessage.id && old.currentMessage.parts == now.currentMessage.parts
            }
}

package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.model.Conversation
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid

/** Scoped to one revised turn. A failed pipe write is already ambiguous, even if flush never returns. */
internal class AgyRevisionSend(val sessionId: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AgyRevisionSend>

    @Volatile var attempted = false
        private set
    @Volatile var exactPrompt: String? = null
        private set

    @Volatile var verifyChoices: (() -> Unit)? = null

    @Synchronized
    fun beforeWrite(params: JsonObject) {
        check(!attempted && sessionId.isNotBlank() && params.str("sessionId") == sessionId) {
            "本轮已发出或会话已变化，请先核对已有结果。"
        }
        verifyChoices?.invoke()
        val prompt = params.arr("prompt")
        if (prompt.isNotEmpty() && prompt.all { it is JsonObject && it.str("type") == "text" && it.str("text") != null }) {
            exactPrompt = prompt.joinToString("") { (it as JsonObject).str("text").orEmpty() }
        }
        attempted = true
    }

    // Keep the unanswered user message durable. Only its empty, local assistant placeholder may disappear.
    fun restoreUnwritten(input: Conversation, current: Conversation, replyId: Uuid?): Conversation? {
        if (attempted || input.id != current.id || input.generation != current.generation ||
            input.assistantId != current.assistantId || input.workspaceCwd != current.workspaceCwd ||
            input.workspaceCwdScoped != current.workspaceCwdScoped
        ) return null
        val source = input.cliSession ?: return null
        val latest = current.cliSession ?: return null
        if (source.agentId != CliAgent.AGY || source.acpSessionId != sessionId || source.agyRevision == null ||
            source.needsHistorySeed || latest.copy(
                needsHistorySeed = source.needsHistorySeed, agyRevisionPending = source.agyRevisionPending,
            ) != source
        ) return null
        val size = input.messageNodes.size
        if (input.messageNodes.lastOrNull()?.role != MessageRole.USER || current.messageNodes.size !in size..size + 1 ||
            current.messageNodes.subList(0, size) != input.messageNodes
        ) return null
        if (current.messageNodes.size > size) {
            val reply = current.messageNodes.last().messages.singleOrNull() ?: return null
            if (reply.id != replyId || reply.role != MessageRole.ASSISTANT || reply.parts.isNotEmpty()) return null
        }
        return current.copy(messageNodes = input.messageNodes, cliSession = source)
    }

    /** The pending reply must still be the only change to the selected message tree. */
    fun recoveredReply(
        input: Conversation,
        current: Conversation,
        candidate: ConversationCliSession,
        partial: UIMessage,
        before: List<Pair<Boolean, String>>,
        after: List<Pair<Boolean, String>>,
    ): UIMessage? {
        val original = input.cliSession ?: return null
        if (input.id != current.id || input.generation != current.generation || current.deletedAt != null ||
            input.assistantId != current.assistantId || input.workspaceCwd != current.workspaceCwd ||
            input.workspaceCwdScoped != current.workspaceCwdScoped || current.cliSession != candidate ||
            original.agentId != CliAgent.AGY || original.acpSessionId != sessionId || original.needsHistorySeed ||
            original.agyRevision == null || original.agyRevisionProof == null || candidate.acpSessionId != sessionId ||
            original.agyRevision != candidate.agyRevision || original.agyRevisionProof != candidate.agyRevisionProof ||
            original.hostKey != candidate.hostKey || original.localBinding != candidate.localBinding ||
            input.messageNodes.lastOrNull()?.role != MessageRole.USER ||
            current.messageNodes.size != input.messageNodes.size + 1 ||
            current.messageNodes.dropLast(1) != input.messageNodes ||
            current.messageNodes.last().messages.singleOrNull() != partial ||
            partial.role != MessageRole.ASSISTANT || partial.stopReason != null ||
            partial.parts.any { it !is UIMessagePart.Text && it !is UIMessagePart.Reasoning }
        ) return null
        val text = reconcile(before, after) ?: return null
        val visible = partial.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        if (!text.startsWith(visible)) return null
        // Keep every already displayed part and append only the verified missing suffix.
        if (visible == text) return partial
        val suffix = text.substring(visible.length)
        val last = partial.parts.lastOrNull()
        val parts = if (last is UIMessagePart.Text) {
            partial.parts.dropLast(1) + last.copy(text = last.text + suffix)
        } else partial.parts + UIMessagePart.Text(suffix)
        return partial.copy(parts = parts)
    }

    /** Both lists must be verified replays of this session. Only an exact one-pair extension proves a reply. */
    fun reconcile(before: List<Pair<Boolean, String>>, after: List<Pair<Boolean, String>>): String? {
        if (!attempted || after.size != before.size + 2 || before != after.subList(0, before.size)) return null
        val prompt = exactPrompt?.takeIf { it.isNotBlank() } ?: return null
        if (after[before.size] != (false to prompt) || !after.last().first) return null
        val text = after.last().second
        val message = UIMessage.assistant(text)
        return text.takeIf { message.agyNotificationPreview() != null }
    }
}

/** A node without a remaining version would require a different native step layout. */
internal fun Conversation.afterAgyVersionDeletion(messageId: Uuid): Conversation? {
    val node = messageNodes.singleOrNull { it.messages.any { message -> message.id == messageId } } ?: return null
    val kept = node.messages.filterNot { it.id == messageId }
    if (kept.isEmpty() || kept.size != node.messages.size - 1 || node.currentMessage.isContextCheckpoint) return null
    val selected = kept.indexOfFirst { it.id == node.currentMessage.id }
        .takeIf { it >= 0 } ?: node.selectIndex.coerceAtMost(kept.lastIndex)
    return copy(messageNodes = messageNodes.map {
        if (it.id == node.id) it.copy(messages = kept, selectIndex = selected) else it
    })
}

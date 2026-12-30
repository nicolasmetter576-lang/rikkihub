package me.rerere.rikkihub.data.projects

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.COLLABORATION_GRANT
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.model.Conversation

private const val CLEAN_SUMMARY = "rk_project_filtered"
private const val WITHHELD = "This project result is no longer available. Request currently authorized content if needed."

// A third-party tool can have the same display name. Only the issued local grant, result metadata,
// or the host's CLI bridge namespace identifies a protected call.
internal fun UIMessagePart.isProjectPart(): Boolean {
    if (this !is UIMessagePart.Tool) return false
    if (output.any { it.metadata?.containsKey(BOARD_GRANT) == true || it.metadata?.containsKey("rk_vault_stamp") == true }) return true
    if ((toolName == PROJECT_BOARD || toolName == "work_vault") && COLLABORATION_GRANT in metadata.orEmpty()) return true
    if (!AcpParts.isAcpTool(this)) return false
    fun fromBridge(raw: String): Boolean {
        val name = raw.removePrefix(AcpParts.TOOL_PREFIX)
        if (!name.startsWith(AcpLocalBridge.NATIVE_PREFIX) && AcpLocalBridge.SERVER_NAME !in name) return false
        return name.contains("rk__project_board") || name.contains("rk__work_vault")
    }
    return fromBridge(toolName) || fromBridge(AcpParts.titleOf(this))
}

internal fun Conversation.summaryMessage(summary: String, cut: Int): UIMessage {
    val result = UIMessage.user(summary)
    if ((0..cut).none { index -> messageNodes[index].currentMessage.parts.any { it.isProjectPart() } }) return result
    return result.copy(parts = listOf(UIMessagePart.Text(summary, JsonObject(mapOf(CLEAN_SUMMARY to JsonPrimitive(true))))))
}

// A legacy summary can contain serialized tool calls. Preserve the checkpoint boundary and original DB record.
internal fun List<UIMessage>.withoutOldProjectCalls(
    access: ProjectAccess? = null,
    enabled: Set<String> = emptySet(),
): List<UIMessage> {
    if (none { message -> ProjectTurn.hasRecord(message) || message.parts.any { it.isProjectPart() } }) return this
    val latestUser = indexOfLast { it.role == MessageRole.USER && !it.isContextCheckpoint && !it.isNoticeOnly() }
    var protectedHistory = false
    return mapIndexed { index, original ->
        val message = ProjectTurn.strip(original)
        if (message.isContextCheckpoint) {
            if (message.isClearContextCheckpoint || message.parts.any { it.metadata?.get(CLEAN_SUMMARY) == JsonPrimitive(true) }) {
                protectedHistory = false
            }
            return@mapIndexed if (protectedHistory) message.copy(
                parts = listOf(UIMessagePart.Text("Prior summary omitted because it may contain restricted project data.")),
            ) else message
        }
        if (message.parts.none { it.isProjectPart() }) return@mapIndexed message
        protectedHistory = true
        message.copy(parts = message.parts.map { part ->
            when {
                !part.isProjectPart() -> part
                part !is UIMessagePart.Tool -> UIMessagePart.Text(WITHHELD)
                latestUser >= 0 && index > latestUser && part.toolName in enabled && access?.permits(part) == true -> part
                else -> part.copy(
                    input = "{}",
                    output = if (part.isExecuted) listOf(UIMessagePart.Text(WITHHELD)) else emptyList(),
                    metadata = JsonObject(mapOf(COLLABORATION_GRANT to JsonPrimitive(""))),
                )
            }
        })
    }
}

internal fun Conversation.withoutProjectHistory(): Conversation {
    val messages = currentMessages
    val clean = messages.withoutOldProjectCalls()
    if (clean === messages) return this
    return copy(messageNodes = messageNodes.mapIndexed { i, node ->
        if (clean[i] === messages[i]) node else node.copy(messages = node.messages.toMutableList().apply {
            set(node.selectIndex, clean[i])
        })
    })
}

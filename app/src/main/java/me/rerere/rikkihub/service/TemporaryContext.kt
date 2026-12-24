package me.rerere.rikkihub.service

import kotlinx.serialization.Serializable
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.model.MemoryFile
import java.util.UUID
import kotlin.uuid.Uuid

@Serializable
internal data class TemporaryContext(
    val title: String,
    val origin: String,
    val original: String,
    val replacement: String?,
)

internal data class TemporarySelection(
    val conversationId: Uuid,
    val role: String,
    val key: String,
    val rule: TemporaryContext,
)

internal data class ContextRequestHit(
    val conversationId: Uuid,
    val runId: String,
    val anchor: String,
    val role: String,
    val source: String,
    val createdAt: Long,
    val title: String,
)

@Serializable
internal data class ContextSourceLink(
    val kind: String,
    val key: String,
    val origin: String,
    val tokens: Int? = null,
)

internal fun UIMessagePart.Tool.canProjectResult() =
    isExecuted && (approvalState == ToolApprovalState.Auto || approvalState == ToolApprovalState.Approved) &&
        !AcpParts.hasPlaceholderOutput(this) && AcpParts.unconfirmedWorkspace(this) == null &&
        !toolName.endsWith("project_board") && !toolName.endsWith("work_vault")

internal fun UIMessage.projectTemporary(policy: ContextPolicy): UIMessage? {
    if (policy.temporary.isEmpty() || isSynthetic || isContextCheckpoint || parts.any(AcpParts::isLocalCommand)) return this
    if (policy.temporary.none { it.key.startsWith("message/$id/") }) return this
    val slots = sourceSlots
    val next = parts.mapIndexed { index, part ->
        val slot = if (slots == null) index else slots.getOrNull(index) ?: return@mapIndexed part
        when (part) {
            is UIMessagePart.Text -> {
                val text = policy.applyTemporary("message/$id/$slot", part.text)
                if (text == part.text) part else part.copy(text = text)
            }
            is UIMessagePart.Tool -> {
                if (!part.canProjectResult()) return@mapIndexed part
                val values = part.output.mapIndexed { offset, item ->
                    if (item !is UIMessagePart.Text) item else {
                        val text = policy.applyTemporary(outputKey(slot, part, offset), item.text)
                        if (text == item.text) item else item.copy(text = text)
                    }
                }
                if (values == part.output) part else part.copy(output = values)
            }
            else -> part
        }
    }
    if (next == parts) return this
    return if (next.all { it is UIMessagePart.Reasoning || it is UIMessagePart.Text && it.text.isBlank() }) null else copy(parts = next)
}

internal fun UIMessage.outputKey(index: Int, tool: UIMessagePart.Tool, offset: Int) =
    "message/$id/$index/${UUID.nameUUIDFromBytes(tool.toolCallId.toByteArray())}/$offset"

internal fun UIMessage.hasTemporaryKey(key: String): Boolean {
    val slot = key.removePrefix("message/$id/")
    val index = slot.substringBefore('/').toIntOrNull() ?: return false
    return when (val part = parts.getOrNull(index)) {
        is UIMessagePart.Text -> slot == index.toString()
        is UIMessagePart.Tool -> {
            val offset = slot.substringAfterLast('/').toIntOrNull() ?: return false
            part.canProjectResult() && part.output.getOrNull(offset) is UIMessagePart.Text &&
                key == outputKey(index, part, offset)
        }
        else -> false
    }
}

internal fun MemoryFile.temporaryKey(memoryId: String) = "memory/$memoryId/$path"

internal fun List<MemoryFile>.projectMemory(policy: ContextPolicy, memoryId: String): List<MemoryFile> {
    if (policy.temporary.isEmpty()) return this
    return map { file ->
        if (file.path != MemoryFile.PROFILE_PATH && file.path != MemoryFile.PREFERENCES_PATH) return@map file
        val text = policy.applyTemporary(file.temporaryKey(memoryId), file.content)
        if (text == file.content) file else file.copy(projection = text)
    }
}

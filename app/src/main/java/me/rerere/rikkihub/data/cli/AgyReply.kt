package me.rerere.rikkihub.data.cli

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.displayTextOf

internal enum class AgyDelivery { ANSWER, WAITING, EMPTY, INTERNAL_ERROR, INCOMPLETE }

internal const val AGY_EXECUTOR_ERROR = "⚠ agent executor error:"
private const val AGY_CONSTRUCTION_ERROR = "⚠ failed to construct executor:"

internal fun String.hasAgyExecutorError(): Boolean {
    var found = false
    for (raw in lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        if (!line.startsWith(AGY_EXECUTOR_ERROR) && !line.startsWith(AGY_CONSTRUCTION_ERROR)) return false
        found = true
    }
    return found
}

// An ACP message can split an executor warning across text chunks, even inside the marker.
internal fun String.endingAgyErrorPrefix(): String {
    val start = lastIndexOf('⚠')
    if (start < 0 || length - start >= AGY_CONSTRUCTION_ERROR.length) return ""
    val suffix = substring(start)
    return if (AGY_EXECUTOR_ERROR.startsWith(suffix) || AGY_CONSTRUCTION_ERROR.startsWith(suffix)) suffix else ""
}

internal fun String.hasVisibleAgyText(): Boolean {
    var index = 0
    while (index < length) {
        val cp = codePointAt(index)
        index += Character.charCount(cp)
        when (cp) {
            0x115F, 0x1160, 0x2800, 0x3164, 0xFFA0, in 0x17B4..0x17B5, in 0x180B..0x180F,
            in 0xFE00..0xFE0F, in 0xFFF0..0xFFF8, in 0xE0000..0xE0FFF -> continue
        }
        when (Character.getType(cp)) {
            Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.SURROGATE.toInt(),
            Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt(),
            Character.SPACE_SEPARATOR.toInt(), Character.LINE_SEPARATOR.toInt(),
            Character.PARAGRAPH_SEPARATOR.toInt() -> continue
            else -> return true
        }
    }
    return false
}

// Before a tool the assistant can announce what it intends to do. Only the final response answers the user.
private fun UIMessage.finalAgyText(): String {
    val boundary = parts.indexOfLast { it is UIMessagePart.Tool && it.toolName != AcpParts.PLAN_TOOL || it is UIMessagePart.ServerTool }
    return parts.subList(boundary + 1, parts.size).filterIsInstance<UIMessagePart.Text>().joinToString("\n") { displayTextOf(it) }
}

internal fun UIMessage.agyDelivery(result: AcpPromptResult, verifiedModelText: Boolean = false): AgyDelivery {
    if (role != MessageRole.ASSISTANT || !result.hasExplicitStopReason || result.stopReason != "end_turn" ||
        result.handoffUncertain || stopReason != null
    ) return AgyDelivery.INCOMPLETE
    if (!verifiedModelText && (toRawText().hasAgyExecutorError() || finalAgyText().hasAgyExecutorError())) {
        return AgyDelivery.INTERNAL_ERROR
    }
    if (result.parked || getTools().any {
        it.isPending || AcpParts.status(it) == "background" && !finalAgyText().hasVisibleAgyText() ||
            it.toolName == AcpParts.ASK_QUESTION &&
            it.approvalState !is ToolApprovalState.Denied &&
            (!it.isExecuted || AcpParts.status(it) == "pending")
    }) return AgyDelivery.WAITING
    return if (finalAgyText().hasVisibleAgyText()) AgyDelivery.ANSWER else AgyDelivery.EMPTY
}

private val agyGrapheme = Regex("""\X""")

internal fun UIMessage.agyNotificationPreview(verifiedModelText: Boolean = false): String? {
    if (role != MessageRole.ASSISTANT || stopReason != null || cliHistoryStatus == "uncertain") return null
    val text = finalAgyText()
    if (!verifiedModelText && text.hasAgyExecutorError()) return null
    return agyGrapheme.findAll(text)
        .dropWhile { !it.value.hasVisibleAgyText() }
        .take(50)
        .joinToString("") { it.value }
        .trimEnd()
        .takeIf { it.isNotEmpty() }
}

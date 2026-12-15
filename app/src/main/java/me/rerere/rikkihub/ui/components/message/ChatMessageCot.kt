package me.rerere.rikkihub.ui.components.message

import androidx.compose.ui.util.fastForEachIndexed
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkihub.data.ai.tools.local.ChartSpec
import me.rerere.rikkihub.data.ai.tools.local.PseudoIo
import me.rerere.rikkihub.utils.extractThinkingTitle

private val STANDALONE_EMPTY_HTML_COMMENT = Regex("^<!--\\s*-->$")
private val ORDERED_LIST_PREFIX = Regex("^\\d+[.)]\\s+")
private const val COMPACT_SUMMARY_MAX_CHARS = 80

/**
 * 思考步骤类型，用于分组 Reasoning、客户端 Tool 和 ServerTool
 */
sealed interface ThinkingStep {
    data class ReasoningStep(
        val reasoning: UIMessagePart.Reasoning,
        val segments: List<String> = extractReasoningSegments(listOf(reasoning)),
        val partIndex: Int = -1,
    ) : ThinkingStep {
        val hasVisibleContent: Boolean
            get() = segments.isNotEmpty()

        val isCompactSummaryList: Boolean
            get() = segments.size >= 2 && segments.all(::isCompactSummarySegment)
    }

    data class ToolStep(
        val tool: UIMessagePart.Tool,
        val partIndex: Int = -1,
    ) : ThinkingStep

    data class ServerToolStep(
        val tool: UIMessagePart.ServerTool,
    ) : ThinkingStep
}

/**
 * 消息部分块类型，用于保持渲染顺序
 */
sealed interface MessagePartBlock {
    data class ThinkingBlock(val steps: List<ThinkingStep>) : MessagePartBlock
    data class ContentBlock(val part: UIMessagePart, val index: Int) : MessagePartBlock
    /** View-only projection of a verified execution; never changes stored parts or tool approval. */
    data class ChartBlock(val spec: ChartSpec, val tool: UIMessagePart.Tool, val index: Int) : MessagePartBlock
}

/**
 * 规范化单段思考文本（仅展示投影，不改动持久化存储）：
 * - 去除首尾空白；
 * - 忽略纯空白和 Codex / Responses 服务端可能下发的独立 `<!-- -->` 占位；
 * - 剥离段尾独立的 `<!-- -->` 占位行（代码块内或行内字面量不受影响）。
 */
internal fun normalizeReasoningSegment(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || STANDALONE_EMPTY_HTML_COMMENT.matches(trimmed)) {
        return null
    }
    if (!trimmed.contains("```") && trimmed.contains("<!--")) {
        val lines = trimmed.lines().toMutableList()
        while (lines.isNotEmpty()) {
            val last = lines.last().trim()
            if (last.isEmpty() || STANDALONE_EMPTY_HTML_COMMENT.matches(last)) {
                lines.removeAt(lines.lastIndex)
            } else {
                break
            }
        }
        val cleaned = lines.joinToString("\n").trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }
    return trimmed
}

/**
 * 提取一组连续 [UIMessagePart.Reasoning] 中的可见思考分段。
 * 保留底层顺序；若同一 OpenAI `reasoningId` 下同时返回内容完全相同的 `SUMMARY_TEXT` 与
 * `REASONING_TEXT`，只展示一次避免重复。
 */
internal fun extractReasoningSegments(parts: List<UIMessagePart.Reasoning>): List<String> {
    val result = ArrayList<String>(parts.size)
    var lastReasoningId: String? = null
    var lastType: ReasoningType? = null
    var lastText: String? = null
    for (part in parts) {
        val normalized = normalizeReasoningSegment(part.reasoning) ?: continue
        val reasoningId = part.metadataAs<OpenAIReasoningMetadata>()?.reasoningId
        if (reasoningId != null &&
            reasoningId == lastReasoningId &&
            part.reasoningType != lastType &&
            normalized == lastText
        ) {
            continue
        }
        result.add(normalized)
        lastReasoningId = reasoningId
        lastType = part.reasoningType
        lastText = normalized
    }
    return result
}

internal fun isCompactSummarySegment(segment: String): Boolean {
    if (segment.isEmpty() || segment.length > COMPACT_SUMMARY_MAX_CHARS) return false
    if ('\n' in segment || '\r' in segment) return false
    if (segment.startsWith("- ") || segment.startsWith("* ") || segment.startsWith("+ ") ||
        segment.startsWith("#") || segment.startsWith(">") || segment.startsWith("```") ||
        segment.startsWith("|") || ORDERED_LIST_PREFIX.containsMatchIn(segment)
    ) {
        return false
    }
    return true
}

internal fun extractStreamingThinkingTitle(
    segments: List<String>,
    fallbackText: String,
): String? {
    fallbackText.extractThinkingTitle()?.let { return it }
    val latest = segments.lastOrNull() ?: return null
    if (!isCompactSummarySegment(latest)) return null
    return latest.removeSurrounding("**").trim().takeIf { it.isNotEmpty() }
}

/**
 * 将 parts 分组成 ThinkingBlock 和 ContentBlock。
 * 连续的 Reasoning 会合并为一个逻辑 [ThinkingStep.ReasoningStep]（仅用于展示投影，不改原始 parts），
 * 连续的 Reasoning、客户端 Tool 和 ServerTool 会被分组到一个 ThinkingBlock 中。
 */
fun List<UIMessagePart>.groupMessageParts(): List<MessagePartBlock> {
    val result = mutableListOf<MessagePartBlock>()
    var currentThinkingSteps = mutableListOf<ThinkingStep>()
    var pendingReasoningParts = mutableListOf<UIMessagePart.Reasoning>()
    var pendingReasoningStartIndex = -1

    fun flushReasoningRun() {
        if (pendingReasoningParts.isEmpty()) return
        val segments = extractReasoningSegments(pendingReasoningParts)
        val mergedText = segments.joinToString("\n\n")
        val mergedReasoning = if (pendingReasoningParts.size == 1 && mergedText == pendingReasoningParts[0].reasoning) {
            pendingReasoningParts[0]
        } else {
            val createdAt = pendingReasoningParts.minOf { it.createdAt }
            val finishedAt = if (pendingReasoningParts.any { it.finishedAt == null }) {
                null
            } else {
                pendingReasoningParts.maxOf { it.finishedAt!! }
            }
            UIMessagePart.Reasoning(
                reasoning = mergedText,
                createdAt = createdAt,
                finishedAt = finishedAt,
                metadata = null,
                reasoningType = pendingReasoningParts[0].reasoningType,
            )
        }
        currentThinkingSteps.add(
            ThinkingStep.ReasoningStep(
                reasoning = mergedReasoning,
                segments = segments,
                partIndex = pendingReasoningStartIndex,
            )
        )
        pendingReasoningParts = mutableListOf()
        pendingReasoningStartIndex = -1
    }

    fun flushThinkingSteps() {
        flushReasoningRun()
        if (currentThinkingSteps.isNotEmpty()) {
            result.add(MessagePartBlock.ThinkingBlock(currentThinkingSteps.toList()))
            currentThinkingSteps = mutableListOf()
        }
    }

    this.fastForEachIndexed { index, part ->
        when (part) {
            is UIMessagePart.Reasoning -> {
                if (pendingReasoningParts.isEmpty()) {
                    pendingReasoningStartIndex = index
                }
                pendingReasoningParts.add(part)
            }

            is UIMessagePart.Tool -> {
                // 伪工具读写的 read 只是等待用户输入的协议步骤，不显示
                if (PseudoIo.isRead(part)) return@fastForEachIndexed
                val chart = ChartSpec.fromTool(part)
                if (chart != null) {
                    flushThinkingSteps()
                    result.add(MessagePartBlock.ChartBlock(chart, part, index))
                } else {
                    flushReasoningRun()
                    currentThinkingSteps.add(ThinkingStep.ToolStep(part, partIndex = index))
                }
            }

            is UIMessagePart.ServerTool -> {
                flushReasoningRun()
                currentThinkingSteps.add(ThinkingStep.ServerToolStep(part))
            }

            else -> {
                flushThinkingSteps()
                result.add(MessagePartBlock.ContentBlock(part, index))
            }
        }
    }
    flushThinkingSteps()
    return result
}

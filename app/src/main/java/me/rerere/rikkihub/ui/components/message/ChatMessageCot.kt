package me.rerere.rikkihub.ui.components.message

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.local.ChartSpec
import me.rerere.rikkihub.data.ai.tools.local.PseudoIo
import me.rerere.rikkihub.data.board.workContact
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.repository.memoryId
import me.rerere.rikkihub.ui.components.message.tools.ToolUIContext
import me.rerere.rikkihub.ui.components.message.tools.ToolUIRegistry
import me.rerere.rikkihub.ui.components.message.tools.localizedTitle
import me.rerere.rikkihub.ui.components.message.tools.reviewInfo
import me.rerere.rikkihub.ui.components.ui.chainOfThoughtMutedColor
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.modifier.shimmer
import me.rerere.rikkihub.utils.extractThinkingTitle
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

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
        val outputOverride: String? = null,
    ) : ThinkingStep

    data class ServerToolStep(
        val tool: UIMessagePart.ServerTool,
    ) : ThinkingStep
}

/**
 * 文本样式下思考链折叠后的一行摘要。
 *
 * 流式阶段展示当前思考标题/耗时或正在运行的工具名；完成后汇总思考时长与工具调用次数。
 */
@Composable
fun ThinkingStepsSummary(
    steps: List<ThinkingStep>,
    loading: Boolean,
    modifier: Modifier = Modifier,
    assistant: Assistant? = null,
    workspaceCwd: String? = null,
) {
    val activeStep = if (loading) steps.lastOrNull { it.isRunning() } else null
    val settings = LocalSettings.current
    AnimatedContent(
        targetState = activeStep,
        contentKey = { step ->
            when (step) {
                is ThinkingStep.ReasoningStep ->
                    "reasoning:${step.reasoning.createdAt}:${extractStreamingThinkingTitle(step.segments, step.reasoning.reasoning)}"

                is ThinkingStep.ToolStep -> "tool:${step.tool.toolCallId}:${step.tool.toolName}"
                is ThinkingStep.ServerToolStep -> "server_tool:${step.tool.toolCallId}:${step.tool.toolName}"
                else -> "finished"
            }
        },
        transitionSpec = {
            (slideInVertically { height -> height } + fadeIn())
                .togetherWith(slideOutVertically { height -> -height } + fadeOut())
                .using(SizeTransform(clip = true))
        },
        modifier = modifier,
    ) { step ->
        when (step) {
            is ThinkingStep.ReasoningStep -> ActiveReasoningSummary(step = step)

            is ThinkingStep.ToolStep -> {
                val tool = step.tool
                val contact = tool.workContact()
                val contactLabelRes = when (contact?.action) {
                    "ask" -> R.string.work_contact_ask
                    "reply" -> R.string.work_contact_reply
                    "wait" -> R.string.work_contact_wait
                    "status" -> R.string.work_contact_status
                    "wake" -> R.string.work_contact_wake
                    "message" -> R.string.work_contact_message
                    else -> null
                }
                val reviewTitle = tool.reviewInfo()?.takeUnless { it.isCommand }?.localizedTitle()
                val title = when {
                    contactLabelRes != null -> stringResource(contactLabelRes)
                    reviewTitle != null -> reviewTitle
                    else -> ToolUIRegistry.resolve(tool, settings.toolOverrides).title(
                        ToolUIContext(
                            tool = tool,
                            arguments = tool.inputAsPartialJson(),
                            content = null,
                            loading = true,
                            memoryId = assistant?.memoryId,
                            workspaceCwd = workspaceCwd,
                        )
                    )
                }
                SummaryText(text = title, loading = true)
            }

            is ThinkingStep.ServerToolStep -> SummaryText(
                text = stringResource(R.string.chat_message_tool_call_generic, step.tool.toolName),
                loading = true,
            )

            else -> SummaryText(text = finishedSummary(steps), loading = false)
        }
    }
}

@Composable
private fun SummaryText(text: String, loading: Boolean) {
    Text(
        text = text,
        style = summaryTextStyle(),
        color = chainOfThoughtMutedColor(),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.shimmer(isLoading = loading),
    )
}

@Composable
private fun ActiveReasoningSummary(
    step: ThinkingStep.ReasoningStep,
    modifier: Modifier = Modifier,
) {
    val reasoning = step.reasoning
    val duration by produceState(resolveReasoningDuration(reasoning, loading = true), reasoning.createdAt) {
        while (true) {
            value = resolveReasoningDuration(reasoning, loading = true, now = Clock.System.now())
            delay(100)
        }
    }
    val title = if (step.hasVisibleContent) {
        extractStreamingThinkingTitle(step.segments, reasoning.reasoning)
    } else {
        null
    }
    val textStyle = summaryTextStyle()
    val color = chainOfThoughtMutedColor()
    Row(
        modifier = modifier.shimmer(isLoading = true),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title ?: if (duration >= 50.milliseconds) {
                stringResource(
                    R.string.deep_thinking_seconds,
                    duration.toDouble(DurationUnit.SECONDS).toFloat(),
                )
            } else {
                stringResource(R.string.deep_thinking)
            },
            style = textStyle,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (title != null && duration >= 50.milliseconds) {
            Text(
                text = duration.toString(DurationUnit.SECONDS, 1),
                style = textStyle,
                color = color,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun summaryTextStyle(): TextStyle =
    MaterialTheme.typography.bodyMedium.copy(fontFamily = LocalTextStyle.current.fontFamily)

@Composable
private fun finishedSummary(steps: List<ThinkingStep>): String {
    val thinkingDuration = steps.fold(Duration.ZERO) { acc, step ->
        val reasoning = (step as? ThinkingStep.ReasoningStep)?.reasoning ?: return@fold acc
        acc + resolveReasoningDuration(reasoning, loading = false)
    }
    val hasReasoning = steps.any { it is ThinkingStep.ReasoningStep }
    val toolCount = steps.count { it is ThinkingStep.ToolStep || it is ThinkingStep.ServerToolStep }

    val parts = buildList {
        if (hasReasoning) {
            if (thinkingDuration >= 50.milliseconds) {
                add(
                    stringResource(
                        R.string.deep_thinking_seconds,
                        thinkingDuration.toDouble(DurationUnit.SECONDS).toFloat(),
                    )
                )
            } else {
                add(stringResource(R.string.deep_thinking))
            }
        }
        if (toolCount > 0) {
            add(stringResource(R.string.chain_of_thought_summary_tools, toolCount))
        }
    }
    return parts.joinToString(" · ").ifEmpty {
        stringResource(R.string.chain_of_thought_summary_steps, steps.size)
    }
}

/** 步骤是否还在进行中；等待审批的工具不算，它会单独显示出来 */
private fun ThinkingStep.isRunning(): Boolean = when (this) {
    is ThinkingStep.ReasoningStep -> reasoning.finishedAt == null
    is ThinkingStep.ToolStep -> !tool.isExecuted && !tool.isPending
    is ThinkingStep.ServerToolStep -> !tool.isFinished
}

/**
 * 消息部分块类型，用于保持渲染顺序
 */
sealed interface MessagePartBlock {
    data class ThinkingBlock(val steps: List<ThinkingStep>) : MessagePartBlock
    data class ContentBlock(
        val part: UIMessagePart,
        val index: Int,
        val shortenedText: String? = null,
    ) : MessagePartBlock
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
 * 将已附带原始下标与显示标记的可见部件分组成 ThinkingBlock 和 ContentBlock，
 * 保证每个 step / ContentBlock 仍携带其在原始 [UIMessage.parts] 中的真实下标。
 */
internal fun groupVisiblePartEntries(
    entries: List<me.rerere.rikkihub.ui.pages.chat.VisiblePartEntry>,
    ignoreMarks: Boolean = false,
): List<MessagePartBlock> {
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

    for (entry in entries) {
        val index = entry.partIndex
        val part = entry.part
        val mark = if (ignoreMarks) null else entry.mark
        when (part) {
            is UIMessagePart.Reasoning -> {
                if (pendingReasoningParts.isEmpty()) {
                    pendingReasoningStartIndex = index
                }
                pendingReasoningParts.add(part)
            }

            is UIMessagePart.Tool -> {
                if (PseudoIo.isRead(part)) continue
                val chart = ChartSpec.fromTool(part)
                if (chart != null) {
                    flushThinkingSteps()
                    result.add(MessagePartBlock.ChartBlock(chart, part, index))
                } else {
                    flushReasoningRun()
                    val outputOverride = if (mark?.kind == me.rerere.rikkihub.data.freehand.ContextDisplay.Kind.TOOL_OUTPUT) {
                        mark.text.orEmpty()
                    } else null
                    currentThinkingSteps.add(ThinkingStep.ToolStep(part, partIndex = index, outputOverride = outputOverride))
                }
            }

            is UIMessagePart.ServerTool -> {
                flushReasoningRun()
                currentThinkingSteps.add(ThinkingStep.ServerToolStep(part))
            }

            is UIMessagePart.Notice -> continue

            else -> {
                flushThinkingSteps()
                val shortened = if (part is UIMessagePart.Text &&
                    mark?.kind == me.rerere.rikkihub.data.freehand.ContextDisplay.Kind.TEXT
                ) {
                    mark.text.orEmpty()
                } else null
                result.add(MessagePartBlock.ContentBlock(part, index, shortenedText = shortened))
            }
        }
    }
    flushThinkingSteps()
    return result
}

/**
 * 将 parts 分组成 ThinkingBlock 和 ContentBlock。
 * 连续的 Reasoning 会合并为一个逻辑 [ThinkingStep.ReasoningStep]（仅用于展示投影，不改原始 parts），
 * 连续的 Reasoning、客户端 Tool 和 ServerTool 会被分组到一个 ThinkingBlock 中。
 */
fun List<UIMessagePart>.groupMessageParts(): List<MessagePartBlock> =
    groupVisiblePartEntries(
        entries = mapIndexed { index, part ->
            me.rerere.rikkihub.ui.pages.chat.VisiblePartEntry(index, part)
        },
        ignoreMarks = true,
    )

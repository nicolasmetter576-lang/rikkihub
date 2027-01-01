package me.rerere.rikkihub.ui.components.message

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEach
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import me.rerere.ai.provider.Model
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.ChainOfThoughtStyle
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkihub.ui.components.ui.ChainOfThoughtScope
import me.rerere.rikkihub.ui.components.ui.stepIconTint
import me.rerere.rikkihub.ui.components.ui.stepLabelColor
import me.rerere.rikkihub.ui.components.ui.stepLabelTextStyle
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.modifier.shimmer
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

private val MIN_DISPLAYED_REASONING_DURATION = 50.milliseconds

enum class ReasoningCardState(val expanded: Boolean) {
    Collapsed(false),
    Preview(true),
    Expanded(true),
}

@Stable
private class ReasoningState(
    val scrollState: ScrollState,
    initialDuration: Duration,
) {
    var expandState by mutableStateOf(ReasoningCardState.Collapsed)
    var duration by mutableStateOf(initialDuration)

    fun onExpandedChange(nextExpanded: Boolean, loading: Boolean) {
        expandState = if (loading) {
            if (nextExpanded) ReasoningCardState.Expanded else ReasoningCardState.Preview
        } else {
            if (nextExpanded) ReasoningCardState.Expanded else ReasoningCardState.Collapsed
        }
    }
}

internal fun isReasoningStepLoading(
    reasoning: UIMessagePart.Reasoning,
    parentLoading: Boolean,
): Boolean = parentLoading && reasoning.finishedAt == null

internal fun resolveReasoningDuration(
    reasoning: UIMessagePart.Reasoning,
    loading: Boolean,
    now: kotlin.time.Instant = Clock.System.now(),
): Duration = (reasoning.finishedAt?.let { it - reasoning.createdAt }
    ?: if (loading) (now - reasoning.createdAt) else Duration.ZERO)
    .coerceAtLeast(Duration.ZERO)

@Composable
private fun rememberReasoningState(
    reasoning: UIMessagePart.Reasoning,
    parentLoading: Boolean,
    keepPreviewWhileTrailing: Boolean,
    previewWhileLoading: Boolean,
): Pair<ReasoningState, Boolean> {
    val settings = LocalSettings.current
    val loading = isReasoningStepLoading(reasoning, parentLoading)
    val scrollState = rememberScrollState()

    val state = remember(reasoning.createdAt) {
        ReasoningState(
            scrollState = scrollState,
            initialDuration = resolveReasoningDuration(reasoning, loading),
        )
    }

    LaunchedEffect(loading, keepPreviewWhileTrailing, previewWhileLoading) {
        if (loading) {
            if (!state.expandState.expanded && settings.displaySetting.showThinkingContent && previewWhileLoading) {
                state.expandState = ReasoningCardState.Preview
            }
            snapshotFlow { scrollState.maxValue }
                .distinctUntilChanged()
                .collect { max ->
                    if (state.expandState == ReasoningCardState.Preview && !scrollState.isScrollInProgress) {
                        scrollState.scrollTo(max)
                    }
                }
        } else if (!keepPreviewWhileTrailing) {
            // 文本样式不自动展开预览，若用户在流式期间手动点开，思考结束时保持用户手动展开状态
            if (previewWhileLoading && state.expandState.expanded) {
                state.expandState = if (settings.displaySetting.autoCloseThinking)
                    ReasoningCardState.Collapsed
                else
                    ReasoningCardState.Expanded
            }
        }
    }

    LaunchedEffect(loading, reasoning.finishedAt) {
        if (loading) {
            while (isActive) {
                state.duration = ((reasoning.finishedAt ?: Clock.System.now()) - reasoning.createdAt)
                    .coerceAtLeast(Duration.ZERO)
                delay(100)
            }
        } else {
            state.duration = (reasoning.finishedAt?.let { it - reasoning.createdAt } ?: Duration.ZERO)
                .coerceAtLeast(Duration.ZERO)
        }
    }

    return state to loading
}

@Composable
internal fun CompactReasoningSummaryList(
    segments: List<String>,
    style: TextStyle,
    loading: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val dotTopPadding = with(LocalDensity.current) {
        ((style.lineHeight.toDp() - 4.dp) / 2f).coerceAtLeast(0.dp)
    }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        segments.fastForEach { segment ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Box(
                    modifier = Modifier
                        .padding(top = dotTopPadding)
                        .size(4.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)),
                )
                Box(modifier = Modifier.weight(1f)) {
                    MarkdownBlock(
                        content = segment,
                        style = style,
                        modifier = Modifier.fillMaxWidth(),
                        isStreaming = loading,
                    )
                }
            }
        }
    }
}

@Composable
private fun ReasoningContent(
    reasoning: UIMessagePart.Reasoning,
    segments: List<String>,
    isCompactSummaryList: Boolean,
    assistant: Assistant?,
    expandState: ReasoningCardState,
    scrollState: ScrollState,
    fadeHeight: Float,
    loading: Boolean,
    isCliSession: Boolean = LocalIsCliSession.current,
    owner: Any? = null,
) {
    val isPreview = expandState == ReasoningCardState.Preview
    val fontSizeRatio = LocalSettings.current.displaySetting.fontSizeRatio
    val bodySmall = MaterialTheme.typography.bodySmall
    val reasoningTextStyle = bodySmall.copy(
        fontSize = bodySmall.fontSize * fontSizeRatio,
        lineHeight = bodySmall.lineHeight * fontSizeRatio,
        fontFamily = LocalTextStyle.current.fontFamily,
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .let { contentModifier ->
                if (isPreview) {
                    contentModifier
                        .graphicsLayer { alpha = 0.99f }
                        .drawWithCache {
                            val brush = Brush.verticalGradient(
                                startY = 0f,
                                endY = size.height,
                                colorStops = arrayOf(
                                    0.0f to Color.Transparent,
                                    (fadeHeight / size.height) to Color.Black,
                                    (1 - fadeHeight / size.height) to Color.Black,
                                    1.0f to Color.Transparent
                                )
                            )
                            onDrawWithContent {
                                drawContent()
                                drawRect(
                                    brush = brush,
                                    size = Size(size.width, size.height),
                                    blendMode = BlendMode.DstIn,
                                )
                            }
                        }
                        .heightIn(max = 100.dp)
                        .verticalScroll(scrollState)
                } else {
                    contentModifier
                }
            }
    ) {
        val displayResult = rememberRegexedDisplay(
            text = reasoning.reasoning,
            role = MessageRole.ASSISTANT,
            settings = LocalSettings.current,
            assistant = assistant,
            isReasoning = true,
            streaming = loading,
            owner = owner,
        )
        val displayText = displayResult.text
        val useCompactBullets = isCompactSummaryList && displayText == reasoning.reasoning
        val reasoningContent = @Composable {
            if (useCompactBullets) {
                CompactReasoningSummaryList(
                    segments = segments,
                    style = reasoningTextStyle,
                    loading = loading,
                )
            } else {
                MarkdownBlock(
                    content = displayText,
                    style = reasoningTextStyle,
                    modifier = Modifier.fillMaxSize(),
                    isStreaming = loading,
                    owner = owner,
                )
            }
        }
        // 流式生成期间不启用 SelectionContainer，避免 selectable 列表并发修改导致的
        // ConcurrentModificationException（详见 ChatMessage.kt 文本块同样处理）。
        if (loading || !displayResult.settled) {
            reasoningContent()
        } else {
            SelectionContainer {
                reasoningContent()
            }
        }
    }
}

@Composable
fun ChainOfThoughtScope.ChatMessageReasoningStep(
    reasoning: UIMessagePart.Reasoning,
    model: Model?,
    assistant: Assistant?,
    fadeHeight: Float = 64f,
    collapsedAdaptiveWidth: Boolean = false,
    isCliSession: Boolean = LocalIsCliSession.current,
    parentLoading: Boolean = false,
    segments: List<String> = extractReasoningSegments(listOf(reasoning)),
    isCompactSummaryList: Boolean = segments.size >= 2 && segments.all(::isCompactSummarySegment),
    keepPreviewWhileTrailing: Boolean = false,
    owner: Any? = null,
) {
    // 文本样式默认收起，生成中也不自动展开预览
    val previewWhileLoading = style == ChainOfThoughtStyle.CARD
    val (state, loading) = rememberReasoningState(reasoning, parentLoading, keepPreviewWhileTrailing, previewWhileLoading)
    val hasVisibleContent = segments.isNotEmpty()
    val hasMeaningfulDuration = state.duration >= MIN_DISPLAYED_REASONING_DURATION
    val thinkingTitle = if (hasVisibleContent) {
        extractStreamingThinkingTitle(segments, reasoning.reasoning)
    } else {
        null
    }
    val showThinkingTitle = loading && thinkingTitle != null
    val chatFontFamily = LocalTextStyle.current.fontFamily
    val labelStyle = stepLabelTextStyle.copy(fontFamily = chatFontFamily)
    val labelColor = stepLabelColor()

    ControlledChainOfThoughtStep(
        expanded = hasVisibleContent && state.expandState == ReasoningCardState.Expanded,
        // 不预览时，生成中收起就直接收起，而不是退回预览
        onExpandedChange = { if (hasVisibleContent) state.onExpandedChange(it, loading && previewWhileLoading) },
        icon = {
            Icon(
                imageVector = HugeIcons.Idea01,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = stepIconTint(cardTint = MaterialTheme.colorScheme.secondary),
            )
        },
        label = {
            if (showThinkingTitle) {
                ReasoningTitle(title = thinkingTitle, style = labelStyle, color = labelColor)
            } else if (!loading && !hasVisibleContent) {
                Text(
                    text = stringResource(R.string.deep_thinking_no_summary),
                    style = labelStyle,
                    color = labelColor,
                )
            } else if (hasMeaningfulDuration) {
                Text(
                    text = stringResource(
                        R.string.deep_thinking_seconds,
                        state.duration.toDouble(DurationUnit.SECONDS).toFloat()
                    ),
                    style = labelStyle,
                    color = labelColor,
                    modifier = Modifier.shimmer(isLoading = loading),
                )
            } else {
                Text(
                    text = stringResource(R.string.deep_thinking),
                    style = labelStyle,
                    color = labelColor,
                    modifier = Modifier.shimmer(isLoading = loading),
                )
            }
        },
        extra = {
            val showRightDuration = hasMeaningfulDuration && (showThinkingTitle || (!loading && !hasVisibleContent))
            if (showRightDuration) {
                Text(
                    text = state.duration.toString(DurationUnit.SECONDS, 1),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = chatFontFamily),
                    color = labelColor,
                    modifier = Modifier.shimmer(isLoading = loading),
                )
            }
        },
        collapsedAdaptiveWidth = collapsedAdaptiveWidth,
        contentVisible = hasVisibleContent && state.expandState != ReasoningCardState.Collapsed,
        content = if (hasVisibleContent) {
            {
                ReasoningContent(
                    reasoning = reasoning,
                    segments = segments,
                    isCompactSummaryList = isCompactSummaryList,
                    assistant = assistant,
                    expandState = state.expandState,
                    scrollState = state.scrollState,
                    fadeHeight = fadeHeight,
                    loading = loading,
                    isCliSession = isCliSession,
                    owner = owner,
                )
            }
        } else {
            null
        },
    )
}


@Composable
private fun ReasoningTitle(title: String, style: TextStyle, color: Color) {
    AnimatedContent(
        targetState = title,
        transitionSpec = {
            (slideInVertically { height -> height } + fadeIn()).togetherWith(
                slideOutVertically { height -> -height } + fadeOut()
            )
        }
    ) {
        Text(
            text = it,
            style = style,
            color = color,
            modifier = Modifier
                .padding(horizontal = 4.dp)
                .shimmer(true),
        )
    }
}

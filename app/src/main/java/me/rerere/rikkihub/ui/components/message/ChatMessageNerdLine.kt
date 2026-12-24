package me.rerere.rikkihub.ui.components.message

import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.GlyphIcon
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.RichTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupPositionProvider
import kotlinx.coroutines.launch
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.CodexReceipt
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Repeat
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.codex.displayIdentity
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.utils.formatNumber
import me.rerere.rikkihub.utils.toFixed
import java.text.NumberFormat

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatMessageNerdLine(
    message: UIMessage,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .88f),
    loading: Boolean = false,
    onOpenContextBreakdown: (() -> Unit)? = null,
) {
    val settings = LocalSettings.current
    if (!settings.displaySetting.showTokenUsage) return
    val usage = message.usage
    if (usage == null && (loading || message.codex == null)) return
    val stats = remember(message, usage?.cacheReadReported, message.lastUsage?.cacheReadReported) {
        usage?.let { message.nerdStats(it) }
    }
    val tooltipState = rememberTooltipState(isPersistent = true)
    val scope = rememberCoroutineScope()
    val window = LocalWindowInfo.current
    val density = LocalDensity.current
    val insets = WindowInsets.safeDrawing
    val position = remember(window, density, insets) { UsagePosition(window, density, insets) }

    TooltipBox(
        positionProvider = position,
        tooltip = {
            RichTooltip(
                title = { Text(stringResource(R.string.chat_message_usage_title)) },
                modifier = Modifier.layout { measurable, constraints ->
                    val anchor = obtainAnchorBounds()?.takeIf { it.isAttached }?.boundsInWindow()
                    val safe = position.visibleArea(layoutDirection)
                    val side = if (anchor == null) safe.height else maxOf(
                        anchor.top.toInt() - safe.top, safe.bottom - anchor.bottom.toInt(),
                    ).coerceAtMost(safe.height)
                    // In a very shallow IME window the title alone can occupy the available side.
                    val room = if (side < 104.dp.roundToPx()) safe.height else side
                    val placeable = measurable.measure(constraints.copy(
                        maxWidth = safe.width.coerceIn(constraints.minWidth, constraints.maxWidth),
                        maxHeight = (room - position.gap).coerceIn(constraints.minHeight, constraints.maxHeight),
                    ))
                    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                },
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.verticalScroll(rememberScrollState()).padding(vertical = 4.dp),
                ) {
                    val attribution = message.codexTiming
                    if (message.hasCodexData && (message.codex == null || attribution != null && attribution.sameSource != true)) {
                        Text(stringResource(
                            if (attribution?.sameSource == false) R.string.codex_usage_mixed else R.string.codex_usage_unconfirmed
                        ))
                    }
                    message.codex?.let { request ->
                        val accounts = org.koin.compose.koinInject<me.rerere.rikkihub.data.codex.CodexAccountRepository>()
                        val account = accounts.accounts.value.find { it.key == request.account }
                        val identity = account?.displayIdentity() ?: stringResource(R.string.codex_relink)
                        Text(if (message.stepCount == 1) identity else stringResource(R.string.codex_usage_last_account, identity))
                        val requestedParts = codexRequestedLineParts(
                            request = request,
                            imageAutoEffortLabel = stringResource(R.string.codex_image_auto_effort),
                        )
                        Text(stringResource(R.string.codex_requested) + " · " + requestedParts.joinToString(" · "))
                        Text(stringResource(R.string.codex_reported) + " · " + listOfNotNull(
                            request.confirmedModel, request.confirmedTier,
                        ).joinToString(" · ").ifBlank { "—" })
                    }
                    if (stats == null) {
                        Text(stringResource(R.string.codex_usage_missing))
                    } else {
                        UsageDetails(message, stats, loading)
                    }
                    if (onOpenContextBreakdown != null) {
                        TextButton(
                            onClick = {
                                tooltipState.dismiss()
                                onOpenContextBreakdown()
                            },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                            modifier = Modifier.testTag("nerd_line_open_context_breakdown"),
                        ) {
                            Text(stringResource(R.string.message_context_records), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        },
        state = tooltipState,
        focusable = true,
        hasAction = onOpenContextBreakdown != null,
        enableUserInput = false,
        modifier = modifier,
    ) {
        ProvideTextStyle(MaterialTheme.typography.labelSmall.copy(color = color)) {
            CompositionLocalProvider(LocalContentColor provides color) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { scope.launch { tooltipState.show() } }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                ) {
                    if (stats == null) {
                        Text(stringResource(R.string.codex_usage_missing))
                        return@FlowRow
                    }
                    if (stats.steps > 1) {
                        StatsItem(
                            icon = { StatsIcon(HugeIcons.Repeat, stringResource(R.string.chat_message_usage_step_count)) },
                            content = { Text(stringResource(R.string.chat_message_usage_steps, stats.steps)) }
                        )
                    }
                    StatsItem(icon = { GlyphIcon(Glyphs.Context, size = 12.dp) }) {
                        val context = stringResource(
                            R.string.chat_message_usage_context_short,
                            stats.contextTokens?.formatNumber() ?: stringResource(R.string.chat_message_usage_unknown)
                        )
                        val cached = stats.lastUsage?.cachedTokens
                        Text(if (cached != null && cached > 0) {
                            context + stringResource(R.string.chat_message_usage_cached_short, cached.formatNumber())
                        } else context)
                    }
                    StatsItem(icon = { GlyphIcon(Glyphs.Output, size = 12.dp) }) {
                        Text(stringResource(
                            R.string.chat_message_usage_output_short,
                            stats.outputTokens?.formatNumber() ?: stringResource(R.string.chat_message_usage_unknown)
                        ))
                    }
                    if (stats.tps != null && (!message.hasCodexData || !loading && message.codexTiming != null)) {
                        StatsItem(icon = { GlyphIcon(Glyphs.Speed, size = 12.dp) }) {
                            val rate = stats.tps.toFixed(1)
                            Text(when {
                                message.hasCodexData -> stringResource(R.string.codex_usage_speed_short, rate)
                                stats.estimated -> stringResource(R.string.chat_message_usage_speed_estimated, rate)
                                else -> "$rate tok/s"
                            })
                        }
                    }
                    UsageStatus(stats)
                }
            }
        }
    }
}

private class UsagePosition(
    private val window: WindowInfo,
    private val density: Density,
    private val insets: WindowInsets,
) : PopupPositionProvider {
    val gap = with(density) { 4.dp.roundToPx() }

    fun visibleArea(direction: LayoutDirection) = IntRect(
        insets.getLeft(density, direction), insets.getTop(density),
        window.containerSize.width - insets.getRight(density, direction),
        window.containerSize.height - insets.getBottom(density),
    )

    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val safe = visibleArea(layoutDirection)
        val above = anchorBounds.top - gap - popupContentSize.height
        val below = anchorBounds.bottom + gap
        val x = anchorBounds.center.x - popupContentSize.width / 2
        return IntOffset(
            x.coerceAtMost(safe.right - popupContentSize.width).coerceAtLeast(safe.left),
            (if (above >= safe.top) above else below)
                .coerceAtMost(safe.bottom - popupContentSize.height).coerceAtLeast(safe.top),
        )
    }
}

@Composable
private fun UsageDetails(message: UIMessage, stats: NerdStats, loading: Boolean) {
    val settings = LocalSettings.current
    val total = stats.total
    val unknown = stringResource(R.string.chat_message_usage_unknown)
    val codex = message.hasCodexData
    val single = message.stepCount == 1
    val timing = message.codexTiming
    val contextLength = when {
        codex && message.codex == null -> null
        codex && !single && timing?.sameSource != true -> null
        timing != null && timing.sameSource != true -> null
        codex && message.contextLength != null -> message.contextLength
        else -> message.modelId?.let { settings.findModelById(it) }?.contextLength?.takeIf { it > 0 }
            ?: message.contextLength
    }
    UsageStatus(stats)
    if (stats.lastUsage != null) {
        ContextUsageBar(
            lastUsage = stats.lastUsage,
            contextLength = contextLength?.takeIf { it > 0 },
            modifier = Modifier.padding(bottom = 8.dp),
        )
    } else if (codex) {
        UsageDetailRow(stringResource(R.string.chat_message_usage_context), unknown)
    } else {
        Text(stringResource(R.string.chat_message_usage_current_unknown))
    }
    if (stats.steps > 1) {
        UsageDetailRow(stringResource(R.string.chat_message_usage_step_count), stats.steps.toString())
    }
    UsageDetailRow(stringResource(R.string.chat_message_usage_total_input), stats.reportedTokens(total.promptTokens)?.exact() ?: unknown)
    if (codex) {
        val missing = stringResource(R.string.codex_usage_unknown)
        val recent = message.lastUsage ?: total.takeIf { single }
        val read = when (recent?.cacheReadReported) {
            true -> recent.cachedTokens.exact()
            false -> unknown
            null -> recent?.cachedTokens?.takeIf { it > 0 }?.exact() ?: missing
        }
        UsageDetailRow(
            stringResource(if (single) R.string.codex_usage_cache_read else R.string.codex_usage_last_read), read,
        )
        if (!single) {
            UsageDetailRow(stringResource(R.string.codex_usage_total_read), total.cachedTokens.takeIf { it > 0 }?.exact() ?: missing)
        }
    } else if (total.cachedTokens > 0) {
        UsageDetailRow(stringResource(R.string.chat_message_usage_total_cached), total.cachedTokens.exact())
    }
    UsageDetailRow(stringResource(R.string.chat_message_usage_total_output), stats.outputTokens?.exact() ?: unknown)
    stats.reportedTokens(total.totalTokens)?.let {
        UsageDetailRow(stringResource(if (codex) R.string.codex_usage_total else R.string.chat_message_usage_reported_total), it.exact())
    }
    if (codex && loading) return
    if (stats.tps != null) {
        val label = when {
            timing != null -> R.string.codex_usage_speed
            codex -> R.string.codex_usage_old_speed
            else -> R.string.chat_message_usage_speed
        }
        UsageDetailRow(stringResource(label), if (stats.estimated) {
            stringResource(R.string.chat_message_usage_speed_estimated, stats.tps.toFixed(1))
        } else "${stats.tps.toFixed(1)} tok/s")
    }
    if (stats.durationMillis != null) {
        val label = when {
            timing != null -> R.string.codex_usage_duration
            codex -> R.string.codex_usage_old_duration
            stats.estimated -> R.string.chat_message_usage_duration_estimated
            else -> R.string.chat_message_usage_duration
        }
        UsageDetailRow(stringResource(label), "${(stats.durationMillis / 1000.0).toFixed(1)}s")
    }
}

@Composable
private fun UsageStatus(stats: NerdStats) {
    when (stats.usageComplete) {
        false -> Text(stringResource(R.string.chat_message_usage_incomplete))
        null -> Text(stringResource(R.string.chat_message_usage_legacy))
        true -> Unit
    }
}

private data class UsageSegment(val label: String, val tokens: Int, val color: Color)

/**
 * 最近逻辑模型步骤的参考用量对照模型窗口；空白不代表下一次请求的精确剩余容量
 */
@Composable
private fun ContextUsageBar(
    lastUsage: TokenUsage,
    contextLength: Int?,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val segments = listOf(
        UsageSegment(stringResource(R.string.chat_message_usage_cached), lastUsage.cachedTokens, colorScheme.primary),
        UsageSegment(
            stringResource(R.string.chat_message_usage_input),
            (lastUsage.promptTokens - lastUsage.cachedTokens).coerceAtLeast(0),
            colorScheme.primary.copy(alpha = 0.45f),
        ),
        UsageSegment(stringResource(R.string.chat_message_usage_output), lastUsage.completionTokens, colorScheme.tertiary),
    ).filter { it.tokens > 0 }
    val contextTokens = lastUsage.promptTokens + lastUsage.completionTokens
    // 窗口未知或已经超出时，占用本身铺满整条
    val capacity = maxOf(contextLength ?: 0, contextTokens, 1)
    val hasFreeSpace = capacity > contextTokens
    val trackColor = colorScheme.surfaceContainerHighest

    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier,
    ) {
        val label = stringResource(R.string.chat_message_usage_context)
        if (contextLength != null) {
            val fraction = contextTokens.toFloat() / contextLength
            UsageDetailRow(
                label, "${contextTokens.formatNumber()} / ${contextLength.formatNumber()} · ${(fraction * 100).toFixed(0)}%",
                valueColor = if (fraction >= 0.9f) colorScheme.error else Color.Unspecified,
            )
        } else {
            UsageDetailRow(label, contextTokens.exact())
        }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
        ) {
            val gap = 2.dp.toPx()
            val radius = CornerRadius(size.height / 2)
            // 每段之间留出间隔；还有空余时最后一段和空余之间也要留
            val gaps = if (hasFreeSpace) segments.size else (segments.size - 1).coerceAtLeast(0)
            val available = size.width - gap * gaps
            var x = 0f
            segments.forEach { segment ->
                if (x >= size.width) return@forEach
                // 太小的段至少画成一个圆点，不然看不出来
                val width = (segment.tokens.toFloat() / capacity * available).coerceAtLeast(size.height)
                drawRoundRect(
                    color = segment.color,
                    topLeft = Offset(x, 0f),
                    size = Size(width.coerceAtMost(size.width - x), size.height),
                    cornerRadius = radius,
                )
                x += width + gap
            }
            if (hasFreeSpace && x < size.width) {
                drawRoundRect(
                    color = trackColor,
                    topLeft = Offset(x, 0f),
                    size = Size(size.width - x, size.height),
                    cornerRadius = radius,
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            segments.forEach { segment ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .background(segment.color, CircleShape)
                    )
                    Text(
                        text = "${segment.label} ${segment.tokens.exact()}",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun UsageDetailRow(label: String, value: String, valueColor: Color = Color.Unspecified) {
    FlowRow(
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = label,
            color = LocalContentColor.current.copy(alpha = 0.7f),
            modifier = Modifier.padding(end = 12.dp),
        )
        Text(text = value, color = valueColor)
    }
}

@Composable
private fun StatsIcon(imageVector: ImageVector, contentDescription: String) {
    Icon(
        imageVector = imageVector,
        contentDescription = contentDescription,
        modifier = Modifier.size(12.dp)
    )
}

@Composable
private fun StatsItem(
    icon: @Composable () -> Unit,
    content: @Composable () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        icon()
        content()
    }
}

internal fun codexRequestedLineParts(
    request: CodexReceipt,
    imageAutoEffortLabel: String,
): List<String> = listOfNotNull(
    request.model,
    request.effort,
    imageAutoEffortLabel.takeIf { request.imageAutoEffort },
    "Fast".takeIf { request.fast },
    request.transport,
    request.fallback,
)

private fun Int.exact(): String = NumberFormat.getIntegerInstance().format(this)

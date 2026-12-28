package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.ForgeCommand
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgeItem
import me.rerere.rikkihub.data.distill.ForgePresentation
import me.rerere.rikkihub.data.distill.ForgeSource
import me.rerere.rikkihub.data.distill.ForgeStep
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon

@Composable
internal fun ForgeWorkbench(
    method: String,
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onExtract: () -> Unit,
    onFreeBlend: () -> Unit,
    onTrial: (String) -> Unit,
    ui: ForgeWorkUi,
) {
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (method) {
                "heart" -> ForgeHeartWork(
                    draft = draft,
                    onChange = onChange,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    onTrial = onTrial,
                    ui = ui,
                )

                "extract" -> ForgeExtractWork(
                    draft = draft,
                    onChange = onChange,
                    styles = styles,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    onExtract = onExtract,
                    onTrial = onTrial,
                    ui = ui,
                )

                "blend" -> ForgeBlendWork(
                    draft = draft,
                    onChange = onChange,
                    styles = styles,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    onFreeBlend = onFreeBlend,
                    onTrial = onTrial,
                    ui = ui,
                )

                "condense" -> ForgeCondenseWork(
                    draft = draft,
                    onChange = onChange,
                    styles = styles,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    onTrial = onTrial,
                    ui = ui,
                )

                "generalize" -> ForgeGeneralizeWork(
                    draft = draft,
                    onChange = onChange,
                    styles = styles,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    onTrial = onTrial,
                    ui = ui,
                )

                "branch" -> ForgeBranchWork(
                    draft = draft,
                    onChange = onChange,
                    styles = styles,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    onTrial = onTrial,
                    ui = ui,
                )

                "feedback" -> ForgeFeedbackWork(
                    draft = draft,
                    onChange = onChange,
                    styles = styles,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    onTrial = onTrial,
                    ui = ui,
                )

                "compare" -> ForgeCompareWork(
                    draft = draft,
                    onChange = onChange,
                    styles = styles,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    ui = ui,
                )

                "temper" -> ForgeTemperWork(
                    draft = draft,
                    onChange = onChange,
                    styles = styles,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    onTrial = onTrial,
                    ui = ui,
                )
            }
        }
    }
}

internal fun forgeCmd(
    action: String = "",
    stepId: String? = null,
    taskIds: List<String> = emptyList(),
    itemIds: List<String> = emptyList(),
    edits: Map<String, String> = emptyMap(),
    name: String = "",
    targetId: String? = null,
    targetRevision: Long? = null,
    originalFormat: Boolean = false,
): ForgeCommand = ForgeCommand(
    operationId = "",
    restoreGeneration = "",
    action = action,
    stepId = stepId,
    taskIds = taskIds,
    itemIds = itemIds,
    edits = edits,
    name = name,
    targetId = targetId,
    targetRevision = targetRevision,
    originalFormat = originalFormat,
)

internal fun List<ForgeStep>.resultStyleSteps(): List<ForgeStep> =
    filter { step ->
        step.status in setOf("done", "partial") &&
            step.output?.style != null &&
            step.effectiveAssessment().canSave
    }

internal fun List<ForgeStep>.resolveActiveResult(draft: ForgeDraft): ForgeStep? {
    val results = resultStyleSteps()
    if (results.isEmpty()) return null
    val selected = draft.resultId?.let { id -> results.lastOrNull { it.id == id } }
    return selected ?: results.lastOrNull()
}

internal fun List<ForgeStep>.resolveActiveAnalysis(
    draft: ForgeDraft,
    kinds: Set<String>,
): ForgeStep? {
    val matching = filter { step ->
        step.kind in kinds &&
            step.status in setOf("done", "partial") &&
            step.output != null &&
            step.effectiveAssessment().canUseAnalysis
    }
    if (matching.isEmpty()) return null
    val selected = draft.analysisId?.let { id -> matching.lastOrNull { it.id == id } }
    return selected ?: matching.lastOrNull()
}

@Composable
internal fun forgeSourceDisplayName(
    source: ForgeSource,
    styles: List<DistillStyleSummary>,
): String {
    if (source.name.isNotBlank()) return source.name
    if (source.kind == "style" && source.styleId.isNotBlank()) {
        styles.firstOrNull { it.id == source.styleId }?.name?.takeIf { it.isNotBlank() }?.let { return it }
    }
    return when (source.kind) {
        "prose" -> stringResource(R.string.forge_work_kind_prose)
        "prompt" -> stringResource(R.string.forge_work_kind_prompt)
        "text" -> stringResource(R.string.forge_work_kind_text)
        else -> stringResource(R.string.forge_work_unnamed_style)
    }
}

/**
 * Frameless section grouping: relies on heading hierarchy and vertical spacing
 * rather than nested bordered cards.
 */
@Composable
internal fun ForgeSectionCard(
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
internal fun ForgeCollapsibleSection(
    title: String,
    summary: String? = null,
    defaultExpanded: Boolean = false,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by remember(title) { mutableStateOf(defaultExpanded) }
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.7f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 42.dp)
                .clickable { expanded = !expanded }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (!summary.isNullOrBlank()) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                contentDescription = stringResource(
                    if (expanded) R.string.forge_work_collapse else R.string.forge_work_expand,
                ),
                modifier = Modifier.size(16.dp),
                tint = colors.onSurfaceVariant,
            )
        }
        if (expanded) {
            content()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeStepSelectorBar(
    steps: List<ForgeStep>,
    selectedStepId: String?,
    onSelect: (String) -> Unit,
    labelRes: Int = R.string.forge_work_round_label,
    modifier: Modifier = Modifier,
) {
    if (steps.size <= 1) return
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        steps.forEachIndexed { idx, step ->
            val selected = step.id == selectedStepId
            CliChoiceChip(
                label = stringResource(labelRes, idx + 1),
                selected = selected,
                onClick = { onSelect(step.id) },
            )
        }
    }
}

@Composable
internal fun ForgeStatusBadge(
    status: String,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val (label, container, content) = when (status) {
        "done" -> Triple(
            stringResource(R.string.forge_shell_status_done),
            colors.primaryContainer.copy(alpha = 0.7f),
            colors.onPrimaryContainer,
        )

        "partial" -> Triple(
            stringResource(R.string.forge_shell_status_partial),
            colors.tertiaryContainer.copy(alpha = 0.75f),
            colors.onTertiaryContainer,
        )

        "failed" -> Triple(
            stringResource(R.string.forge_shell_status_failed),
            colors.errorContainer,
            colors.onErrorContainer,
        )

        "stopped" -> Triple(
            stringResource(R.string.forge_shell_status_stopped),
            colors.surfaceContainerHighest,
            colors.onSurfaceVariant,
        )

        "unconfirmed" -> Triple(
            stringResource(R.string.forge_shell_status_unconfirmed),
            colors.errorContainer.copy(alpha = 0.8f),
            colors.onErrorContainer,
        )

        "running" -> Triple(
            stringResource(R.string.forge_shell_status_running),
            colors.secondaryContainer,
            colors.onSecondaryContainer,
        )

        "queued" -> Triple(
            stringResource(R.string.forge_shell_status_queued),
            colors.surfaceContainerHighest,
            colors.onSurfaceVariant,
        )

        else -> Triple(
            stringResource(R.string.forge_shell_status_done),
            colors.surfaceContainerHighest,
            colors.onSurfaceVariant,
        )
    }
    CompactInlineTag(
        text = label,
        containerColor = container,
        contentColor = content,
        modifier = modifier,
    )
}

@Composable
internal fun ForgeNoticeBanner(
    text: String,
    isWarning: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val bg: Color = if (isWarning) colors.errorContainer.copy(alpha = 0.55f) else colors.secondaryContainer.copy(alpha = 0.5f)
    val fg: Color = if (isWarning) colors.onErrorContainer else colors.onSecondaryContainer
    Surface(
        shape = MaterialTheme.shapes.small,
        color = bg,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.Top,
        ) {
            if (isWarning) {
                Icon(
                    imageVector = HugeIcons.Alert02,
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.padding(top = 1.dp).size(14.dp),
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = fg,
            )
        }
    }
}

@Composable
internal fun ForgeStepMetaNotices(
    step: ForgeStep,
    modifier: Modifier = Modifier,
) {
    // Never treat live in-flight partial captures as terminal warnings.
    if (step.isActiveStatus()) return
    val output = step.output ?: return
    val assessment = step.effectiveAssessment()
    val hasIncomplete = assessment.incomplete
    val unchangedCount = assessment.unchangedItemIds.size
    val hasTruncated = step.total > 0 && step.end > 0 && step.end < step.total
    val localizedWarnings = remember(output.warnings) {
        output.warnings.map { ForgePresentation.warningRes(it) }.distinct()
    }
    if (!hasIncomplete && unchangedCount == 0 && !hasTruncated && localizedWarnings.isEmpty()) return

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (hasIncomplete) {
            ForgeNoticeBanner(
                text = stringResource(R.string.forge_work_partial_notice),
                isWarning = true,
            )
        } else if (unchangedCount > 0) {
            ForgeNoticeBanner(
                text = stringResource(R.string.forge_shell_notice_unchanged_items, unchangedCount),
                isWarning = false,
            )
        }
        if (hasTruncated) {
            ForgeNoticeBanner(
                text = stringResource(R.string.forge_work_truncated_notice, step.end, step.total),
                isWarning = false,
            )
        }
        if (localizedWarnings.isNotEmpty()) {
            var showWarnings by remember(step.id) { mutableStateOf(false) }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = { showWarnings = !showWarnings },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Text(
                        text = stringResource(R.string.forge_work_warnings_title, localizedWarnings.size),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                if (showWarnings) {
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            localizedWarnings.forEach { resId ->
                                Text(
                                    text = "• ${stringResource(resId)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private val ENUM_DETAIL_KEYS = setOf(
    "cause",
    "status",
    "violation",
    "escalated",
    "locked",
    "hasLockedTarget",
)

@Composable
internal fun forgeDetailKeyLabel(key: String): String {
    val res = ForgePresentation.keyRes(key) ?: return ""
    return stringResource(res)
}

@Composable
internal fun ForgeItemDetailsBlock(
    item: ForgeItem,
    excludeKeys: Set<String> = emptySet(),
    modifier: Modifier = Modifier,
    method: String = "",
    stepKind: String = "",
) {
    val allowedKeys = remember(method, stepKind, item.kind) {
        if (method.isNotBlank() && stepKind.isNotBlank()) {
            ForgePresentation.allowedKeys(method, stepKind, item.kind)
        } else {
            null
        }
    }

    val matchedTasksCount = item.details["matchedTasks"]?.toIntOrNull()?.takeIf { it >= 0 }
    val completedTasksCount = item.details["completedTasks"]?.toIntOrNull()?.takeIf { it >= 0 }
    val showMergedTasks = (allowedKeys == null || "matchedTasks" in allowedKeys || "completedTasks" in allowedKeys) &&
        "matchedTasks" !in excludeKeys &&
        "completedTasks" !in excludeKeys &&
        matchedTasksCount != null

    val entries = remember(item.details, excludeKeys, allowedKeys) {
        item.details.entries.mapNotNull { (key, rawValue) ->
            if (rawValue.isBlank()) return@mapNotNull null
            if (key in excludeKeys || key.lowercase() in excludeKeys) return@mapNotNull null
            if (key == "matchedTasks" || key == "completedTasks") return@mapNotNull null
            if (allowedKeys != null && key !in allowedKeys) return@mapNotNull null
            val labelRes = ForgePresentation.keyRes(key) ?: return@mapNotNull null
            if (key == "hasLockedTarget") {
                if (rawValue != "true") return@mapNotNull null
                val valRes = ForgePresentation.valueRes(key, "true") ?: return@mapNotNull null
                return@mapNotNull Triple(labelRes, valRes, null as String?)
            }
            if (key in ENUM_DETAIL_KEYS) {
                val valRes = ForgePresentation.valueRes(key, rawValue) ?: return@mapNotNull null
                Triple(labelRes, valRes, null as String?)
            } else {
                Triple(labelRes, null as Int?, rawValue)
            }
        }
    }

    if (entries.isEmpty() && !showMergedTasks) return
    SelectionContainer {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (showMergedTasks && matchedTasksCount != null) {
                val taskText = if (completedTasksCount != null && completedTasksCount > 0) {
                    stringResource(R.string.forge_shell_detail_tasks_ratio, matchedTasksCount, completedTasksCount)
                } else {
                    stringResource(R.string.forge_shell_detail_tasks_count, matchedTasksCount)
                }
                Text(
                    text = taskText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            entries.forEach { (labelRes, valueRes, rawText) ->
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = stringResource(labelRes),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = valueRes?.let { stringResource(it) } ?: rawText.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.draw.clip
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
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.ForgeCommand
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgeItem
import me.rerere.rikkihub.data.distill.ForgeSource
import me.rerere.rikkihub.data.distill.ForgeStep
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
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
) {
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (method) {
                "heart" -> ForgeHeartWork(
                    draft = draft,
                    onChange = onChange,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    onTrial = onTrial,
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
                )

                "condense" -> ForgeCondenseWork(
                    draft = draft,
                    onChange = onChange,
                    styles = styles,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    onTrial = onTrial,
                )

                "generalize" -> ForgeGeneralizeWork(
                    draft = draft,
                    onChange = onChange,
                    styles = styles,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    onTrial = onTrial,
                )

                "branch" -> ForgeBranchWork(
                    draft = draft,
                    onChange = onChange,
                    styles = styles,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    onTrial = onTrial,
                )

                "feedback" -> ForgeFeedbackWork(
                    draft = draft,
                    onChange = onChange,
                    styles = styles,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    onTrial = onTrial,
                )

                "compare" -> ForgeCompareWork(
                    draft = draft,
                    onChange = onChange,
                    styles = styles,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                )

                "temper" -> ForgeTemperWork(
                    draft = draft,
                    onChange = onChange,
                    styles = styles,
                    steps = steps,
                    busy = busy,
                    onCommand = onCommand,
                    onTrial = onTrial,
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
    filter { it.output?.style != null }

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
    val matching = filter { it.kind in kinds && it.output != null }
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

@Composable
internal fun ForgeSectionCard(
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.small,
        color = colors.surfaceContainerLow,
        border = BorderStroke(
            width = if (highlighted) 0.9.dp else 0.5.dp,
            color = if (highlighted) colors.primary.copy(alpha = 0.45f) else colors.outlineVariant.copy(alpha = 0.65f),
        ),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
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
    Surface(
        shape = MaterialTheme.shapes.small,
        color = colors.surfaceContainerLow,
        border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.6f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.extraSmall)
                    .clickable { expanded = !expanded }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (!summary.isNullOrBlank()) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.labelSmall,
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
                    modifier = Modifier.size(15.dp),
                    tint = colors.onSurfaceVariant,
                )
            }
            if (expanded) {
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
                content()
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeActionBar(
    primaryLabel: String,
    primaryEnabled: Boolean,
    busy: Boolean,
    onPrimary: () -> Unit,
    onPreview: (() -> Unit)? = null,
    previewEnabled: Boolean = primaryEnabled,
    estimateText: String? = null,
    secondaryLabel: String? = null,
    secondaryEnabled: Boolean = true,
    onSecondary: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (!estimateText.isNullOrBlank()) {
            Text(
                text = estimateText,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (onPreview != null) {
                OutlinedButton(
                    onClick = onPreview,
                    enabled = previewEnabled && !busy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(HugeIcons.Eye, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.forge_work_preview),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            if (secondaryLabel != null && onSecondary != null) {
                OutlinedButton(
                    onClick = onSecondary,
                    enabled = secondaryEnabled && !busy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = secondaryLabel,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            Button(
                onClick = onPrimary,
                enabled = primaryEnabled && !busy,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
            ) {
                Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(5.dp))
                Text(
                    text = if (busy) stringResource(R.string.forge_work_running) else primaryLabel,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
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
            stringResource(R.string.forge_work_status_done),
            colors.primaryContainer.copy(alpha = 0.7f),
            colors.onPrimaryContainer,
        )

        "partial" -> Triple(
            stringResource(R.string.forge_work_status_partial),
            colors.tertiaryContainer.copy(alpha = 0.75f),
            colors.onTertiaryContainer,
        )

        "failed" -> Triple(
            stringResource(R.string.forge_work_status_failed),
            colors.errorContainer,
            colors.onErrorContainer,
        )

        "stopped" -> Triple(
            stringResource(R.string.forge_work_status_stopped),
            colors.surfaceContainerHighest,
            colors.onSurfaceVariant,
        )

        "unconfirmed" -> Triple(
            stringResource(R.string.forge_work_status_unconfirmed),
            colors.errorContainer.copy(alpha = 0.8f),
            colors.onErrorContainer,
        )

        "running" -> Triple(
            stringResource(R.string.forge_work_status_running),
            colors.secondaryContainer,
            colors.onSecondaryContainer,
        )

        "queued" -> Triple(
            stringResource(R.string.forge_work_status_queued),
            colors.surfaceContainerHighest,
            colors.onSurfaceVariant,
        )

        else -> Triple(
            status,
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
        shape = MaterialTheme.shapes.extraSmall,
        color = bg,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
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
    val output = step.output ?: return
    val hasPartial = output.partial || step.status == "partial"
    val hasTruncated = step.total > 0 && step.end > 0 && step.end < step.total
    if (!hasPartial && !hasTruncated && output.warnings.isEmpty()) return

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (hasPartial) {
            ForgeNoticeBanner(
                text = stringResource(R.string.forge_work_partial_notice),
                isWarning = true,
            )
        }
        if (hasTruncated) {
            ForgeNoticeBanner(
                text = stringResource(R.string.forge_work_truncated_notice, step.end, step.total),
                isWarning = false,
            )
        }
        if (output.warnings.isNotEmpty()) {
            var showWarnings by remember(step.id) { mutableStateOf(false) }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = { showWarnings = !showWarnings },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Text(
                        text = stringResource(R.string.forge_work_warnings_title, output.warnings.size),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                if (showWarnings) {
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            output.warnings.forEach { warning ->
                                Text(
                                    text = "• $warning",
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

@Composable
internal fun forgeDetailKeyLabel(key: String): String = when (key.lowercase()) {
    "common" -> stringResource(R.string.forge_work_detail_common)
    "differences", "difference" -> stringResource(R.string.forge_work_detail_differences)
    "conflicts", "conflict" -> stringResource(R.string.forge_work_detail_conflicts)
    "unique" -> stringResource(R.string.forge_work_detail_unique)
    "impact" -> stringResource(R.string.forge_work_detail_impact)
    "cause", "category_cause" -> stringResource(R.string.forge_work_detail_cause)
    "coverage", "occurrence", "occurrences" -> stringResource(R.string.forge_work_detail_coverage)
    "requirement", "rule" -> stringResource(R.string.forge_work_detail_requirement)
    "lost", "losttrait", "tradeoff", "lost_distinctiveness" -> stringResource(R.string.forge_work_detail_lost)
    "decision", "decisions", "decision_refs", "decisionrefs", "provisionalchoice" -> stringResource(R.string.forge_work_detail_decision)
    "lock_conflict", "locked_conflict", "lockviolation", "lockviolations", "violatedlocks", "locked" -> stringResource(R.string.forge_work_detail_lock_conflict)
    "dedup_target", "kept_in", "keptin", "keptcheck" -> stringResource(R.string.forge_work_detail_dedup_target)
    "category", "kind", "status" -> stringResource(R.string.forge_work_detail_category)
    else -> key.replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
}

private val INTERNAL_DETAIL_KEYS = setOf(
    "method",
    "preservemarkdown",
    "countmetric",
    "isdelete",
    "beforevisiblecount",
    "aftervisiblecount",
    "visibledelta",
    "granularity",
    "mergedoverlap",
    "samplekind",
    "ref",
    "originalseverity",
    "reasonmissing",
    "part",
    "unassignedtarget",
    "sourcestyleid",
    "sourceversionid",
    "sourcerevision",
)

@Composable
internal fun ForgeItemDetailsBlock(
    item: ForgeItem,
    excludeKeys: Set<String> = emptySet(),
    modifier: Modifier = Modifier,
) {
    val entries = remember(item.details, excludeKeys) {
        item.details.entries.filter { (k, v) ->
            val lower = k.lowercase()
            v.isNotBlank() && lower !in excludeKeys && lower !in INTERNAL_DETAIL_KEYS
        }
    }
    if (entries.isEmpty()) return
    SelectionContainer {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            entries.forEach { (key, value) ->
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = forgeDetailKeyLabel(key),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = value,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

package me.rerere.rikkihub.ui.pages.distill

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillFormatRenderer
import me.rerere.rikkihub.data.distill.ForgeCommand
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgeStep
import me.rerere.rikkihub.data.distill.ForgeStyle
import me.rerere.rikkihub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon

internal data class ForgeBlockDiffEntry(
    val blockId: String,
    val title: String,
    val before: String?,
    val after: String,
    val status: String, // "added" | "changed" | "unchanged"
)

internal fun computeForgeBlockDiffs(
    original: ForgeStyle?,
    candidate: ForgeStyle,
): List<ForgeBlockDiffEntry> {
    if (original == null) {
        return candidate.blocks.map { block ->
            ForgeBlockDiffEntry(
                blockId = block.id,
                title = block.title.ifBlank { block.key ?: block.id.take(6) },
                before = null,
                after = block.content,
                status = "added",
            )
        }
    }
    val byId = original.blocks.associateBy { it.id }
    val byKey = original.blocks.filter { !it.key.isNullOrBlank() }.associateBy { it.key!! }
    return candidate.blocks.map { block ->
        val prev = byId[block.id] ?: block.key?.let { byKey[it] }
        val status = when {
            prev == null -> "added"
            prev.content.trim() == block.content.trim() -> "unchanged"
            else -> "changed"
        }
        ForgeBlockDiffEntry(
            blockId = block.id,
            title = block.title.ifBlank { block.key ?: block.id.take(6) },
            before = prev?.content,
            after = block.content,
            status = status,
        )
    }
}

internal fun renderForgeStyleText(style: ForgeStyle): String {
    if (style.rendered.isNotBlank()) return style.rendered
    return DistillFormatRenderer.renderAssistantPreview(
        blocks = style.blocks.map { it.toFormatInput() },
        outputFormat = style.format,
    ).combinedText
}

/**
 * Shared candidate result, diff/report, inline block editor, trial write, and save-style panel.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeResultSection(
    method: String,
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onTrial: ((String) -> Unit)? = null,
    reportTabLabelRes: Int = R.string.forge_work_tab_report,
    trialTabLabelRes: Int = R.string.forge_work_tab_trial,
    saveButtonLabelRes: Int = R.string.forge_work_save_style_btn,
    extraReportContent: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val resultSteps = remember(steps) { steps.resultStyleSteps() }
    val activeStep = remember(steps, draft.resultId) { steps.resolveActiveResult(draft) } ?: return
    val style = activeStep.output?.style ?: return

    val context = LocalContext.current
    val toaster = LocalToaster.current
    val colors = MaterialTheme.colorScheme

    var activeTab by remember(method) { mutableIntStateOf(0) } // 0=draft, 1=report, 2=trial
    var draftViewMode by remember(activeStep.id) { mutableIntStateOf(0) } // 0=blocks, 1=rendered, 2=edit
    val edits = remember(activeStep.id) { mutableStateMapOf<String, String>() }
    var saveName by remember(activeStep.id, style.name) { mutableStateOf(style.name) }

    LaunchedEffect(activeStep.id) {
        edits.clear()
        style.blocks.forEach { block -> edits[block.id] = block.content }
    }
    LaunchedEffect(activeStep.id, style.blocks.size) {
        style.blocks.forEach { block ->
            if (block.id !in edits) edits[block.id] = block.content
        }
    }

    val dirtyEdits = remember(style.blocks, edits.toMap()) {
        style.blocks.mapNotNull { block ->
            val current = edits[block.id]
            if (current != null && current != block.content) block.id to current else null
        }.toMap()
    }

    val trialSteps = remember(steps) {
        steps.filter { it.kind in setOf("write", "write_original", "rewrite") }
    }
    val maxBaseRevision = remember(steps) { steps.maxOfOrNull { it.baseRevision } ?: 0L }
    val primaryStyleId = draft.sources.firstOrNull { it.kind == "style" }?.styleId?.takeIf { it.isNotBlank() }

    ForgeSectionCard(highlighted = true, modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = style.name.ifBlank { stringResource(R.string.forge_work_result_title) },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (activeStep.baseRevision < maxBaseRevision) {
                CompactInlineTag(
                    text = stringResource(R.string.forge_work_based_on_earlier),
                    containerColor = colors.tertiaryContainer,
                    contentColor = colors.onTertiaryContainer,
                )
            }
            ForgeStatusBadge(status = activeStep.status)
        }

        ForgeStepSelectorBar(
            steps = resultSteps,
            selectedStepId = activeStep.id,
            onSelect = { id -> onChange(draft.copy(resultId = id)) },
            labelRes = R.string.forge_work_result_label,
        )

        ForgeStepMetaNotices(step = activeStep)

        if (activeStep.kind == "edit" && trialSteps.any { it.seq < activeStep.seq }) {
            ForgeNoticeBanner(
                text = stringResource(R.string.forge_work_edited_stale_trial),
                isWarning = false,
            )
        }

        // Top-level 3 tabs: Draft / Report / Trial
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            CliChoiceChip(
                label = stringResource(R.string.forge_work_tab_draft),
                selected = activeTab == 0,
                onClick = { activeTab = 0 },
            )
            CliChoiceChip(
                label = stringResource(reportTabLabelRes),
                selected = activeTab == 1,
                onClick = { activeTab = 1 },
            )
            CliChoiceChip(
                label = stringResource(trialTabLabelRes),
                selected = activeTab == 2,
                onClick = { activeTab = 2 },
            )
        }

        when (activeTab) {
            0 -> {
                ForgeCandidateDraftTab(
                    style = style,
                    viewMode = draftViewMode,
                    onViewModeChange = { draftViewMode = it },
                    edits = edits,
                    dirtyEdits = dirtyEdits,
                    busy = busy,
                    onSaveEdits = {
                        onCommand("draft", forgeCmd(action = "edit", stepId = activeStep.id, edits = dirtyEdits))
                    },
                    onResetEdits = {
                        style.blocks.forEach { block -> edits[block.id] = block.content }
                    },
                )
            }

            1 -> {
                ForgeCandidateReportTab(
                    step = activeStep,
                    style = style,
                    extraReportContent = extraReportContent,
                )
            }

            2 -> {
                ForgeCandidateTrialTab(
                    draft = draft,
                    onChange = onChange,
                    activeStep = activeStep,
                    trialSteps = trialSteps,
                    hasOriginalSource = activeStep.original != null || primaryStyleId != null,
                    styleIdForBank = primaryStyleId,
                    busy = busy,
                    onCommand = onCommand,
                )
            }
        }

        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))

        // Save as new style + Copy + Open existing Trial
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = saveName,
                onValueChange = { saveName = it },
                label = { Text(stringResource(R.string.forge_work_save_name_label)) },
                placeholder = { Text(stringResource(R.string.forge_work_save_name_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Button(
                    onClick = {
                        val trimmed = saveName.trim()
                        if (trimmed.isEmpty()) {
                            toaster.show(context.getString(R.string.forge_work_save_need_name), ToastType.Warning)
                        } else {
                            onCommand("save-style", forgeCmd(stepId = activeStep.id, name = trimmed))
                        }
                    },
                    enabled = !busy && activeStep.status == "done",
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(stringResource(saveButtonLabelRes), style = MaterialTheme.typography.labelLarge)
                }

                OutlinedButton(
                    onClick = {
                        val text = renderForgeStyleText(style)
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("forge_style", text))
                        toaster.show(context.getString(R.string.forge_work_copied), ToastType.Success)
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(HugeIcons.Copy01, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.forge_work_copy), style = MaterialTheme.typography.labelMedium)
                }

                val trialTargetId = style.styleId?.takeIf { it.isNotBlank() } ?: primaryStyleId
                if (onTrial != null && trialTargetId != null) {
                    TextButton(
                        onClick = { onTrial(trialTargetId) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(stringResource(R.string.forge_work_open_trial), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeCandidateDraftTab(
    style: ForgeStyle,
    viewMode: Int,
    onViewModeChange: (Int) -> Unit,
    edits: MutableMap<String, String>,
    dirtyEdits: Map<String, String>,
    busy: Boolean,
    onSaveEdits: () -> Unit,
    onResetEdits: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            CliChoiceChip(
                label = stringResource(R.string.forge_work_view_blocks),
                selected = viewMode == 0,
                onClick = { onViewModeChange(0) },
            )
            CliChoiceChip(
                label = stringResource(R.string.forge_work_view_rendered),
                selected = viewMode == 1,
                onClick = { onViewModeChange(1) },
            )
            CliChoiceChip(
                label = stringResource(R.string.forge_work_view_edit),
                selected = viewMode == 2,
                onClick = { onViewModeChange(2) },
            )
        }

        when (viewMode) {
            0 -> {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        style.blocks.forEach { block ->
                            ForgeBlockCard(block = block)
                        }
                    }
                }
            }

            1 -> {
                val rendered = remember(style) { renderForgeStyleText(style) }
                Surface(
                    shape = MaterialTheme.shapes.extraSmall,
                    color = colors.surface,
                    border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    SelectionContainer {
                        MarkdownBlock(
                            content = rendered,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                        )
                    }
                }
            }

            2 -> {
                if (dirtyEdits.isNotEmpty()) {
                    ForgeNoticeBanner(
                        text = stringResource(R.string.forge_work_unsaved_edits),
                        isWarning = false,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    style.blocks.forEach { block ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = block.title.ifBlank { block.key ?: block.id.take(6) },
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                if (!block.enabled) {
                                    CompactInlineTag(
                                        text = stringResource(R.string.forge_work_disabled_block),
                                        containerColor = colors.surfaceContainerHighest,
                                        contentColor = colors.onSurfaceVariant,
                                    )
                                }
                            }
                            OutlinedTextField(
                                value = edits[block.id] ?: block.content,
                                onValueChange = { edits[block.id] = it },
                                minLines = 2,
                                maxLines = 12,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(
                        onClick = onSaveEdits,
                        enabled = dirtyEdits.isNotEmpty() && !busy,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(stringResource(R.string.forge_work_save_edits), style = MaterialTheme.typography.labelLarge)
                    }
                    if (dirtyEdits.isNotEmpty()) {
                        OutlinedButton(
                            onClick = onResetEdits,
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(stringResource(R.string.forge_work_reset), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ForgeBlockCard(block: DistillBlock) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = colors.surface,
        border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 9.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = block.title.ifBlank { block.key ?: block.id.take(6) },
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.primary,
                )
                if (!block.enabled) {
                    CompactInlineTag(
                        text = stringResource(R.string.forge_work_disabled_block),
                        containerColor = colors.surfaceContainerHighest,
                        contentColor = colors.onSurfaceVariant,
                    )
                }
            }
            Text(
                text = block.content,
                style = MaterialTheme.typography.bodySmall,
                color = if (block.enabled) colors.onSurface else colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ForgeCandidateReportTab(
    step: ForgeStep,
    style: ForgeStyle,
    extraReportContent: (@Composable () -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val diffs = remember(step.original, style) {
        if (step.original != null) computeForgeBlockDiffs(step.original, style) else emptyList()
    }
    val diffMap = remember(diffs) { diffs.associateBy { it.blockId } }
    val items = step.output?.items.orEmpty()

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        extraReportContent?.invoke()

        // Column 1: Local actual text diff (computed locally from step.original vs style)
        if (diffs.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.forge_work_diff_section),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        diffs.forEach { diff ->
                            Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = colors.surface,
                                border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.6f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = diff.title,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.weight(1f),
                                        )
                                        CompactInlineTag(
                                            text = when (diff.status) {
                                                "added" -> stringResource(R.string.forge_work_diff_added)
                                                "changed" -> stringResource(R.string.forge_work_diff_changed)
                                                else -> stringResource(R.string.forge_work_diff_unchanged)
                                            },
                                            containerColor = when (diff.status) {
                                                "added" -> colors.primaryContainer
                                                "changed" -> colors.secondaryContainer
                                                else -> colors.surfaceContainerHighest
                                            },
                                            contentColor = when (diff.status) {
                                                "added" -> colors.onPrimaryContainer
                                                "changed" -> colors.onSecondaryContainer
                                                else -> colors.onSurfaceVariant
                                            },
                                        )
                                    }
                                    if (diff.status == "changed" && !diff.before.isNullOrBlank()) {
                                        Text(
                                            text = stringResource(R.string.forge_work_diff_before),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.error,
                                        )
                                        Text(
                                            text = diff.before,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                        Text(
                                            text = stringResource(R.string.forge_work_diff_after),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.primary,
                                        )
                                        Text(
                                            text = diff.after,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    } else if (diff.status == "added") {
                                        Text(
                                            text = diff.after,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Column 2: Model explanation items (strictly separated from local diff)
        if (items.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.forge_work_rationale_section),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items.forEach { item ->
                            val claimedNoActualDiff = item.targets.isNotEmpty() &&
                                diffMap.isNotEmpty() &&
                                item.targets.all { tid -> diffMap[tid]?.status == "unchanged" }
                            Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = colors.surface,
                                border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.6f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = item.title.ifBlank { item.kind },
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (claimedNoActualDiff) {
                                            CompactInlineTag(
                                                text = stringResource(R.string.forge_work_diff_unchanged),
                                                containerColor = colors.tertiaryContainer,
                                                contentColor = colors.onTertiaryContainer,
                                            )
                                        }
                                    }
                                    if (item.reason.isNotBlank()) {
                                        Text(
                                            text = item.reason,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                    if (item.proposal.isNotBlank()) {
                                        Text(
                                            text = item.proposal,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                    ForgeItemDetailsBlock(item = item)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeCandidateTrialTab(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    activeStep: ForgeStep,
    trialSteps: List<ForgeStep>,
    hasOriginalSource: Boolean,
    styleIdForBank: String?,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ForgeTaskSection(
            draft = draft,
            onChange = onChange,
            styleIdForBank = styleIdForBank,
            showIdentityConfig = true,
            compactDefault = true,
        )

        val taskIds = remember(draft.tasks) { draft.tasks.map { it.id } }
        val canRunTrial = draft.tasks.isNotEmpty() && activeStep.status == "done"
        ForgeActionBar(
            primaryLabel = stringResource(R.string.forge_work_trial_run),
            primaryEnabled = canRunTrial,
            busy = busy,
            estimateText = if (canRunTrial) {
                stringResource(R.string.forge_work_request_estimate, draft.tasks.size)
            } else null,
            onPreview = {
                onCommand(
                    "preview",
                    forgeCmd(action = "write", stepId = activeStep.id, taskIds = taskIds),
                )
            },
            onPrimary = {
                onCommand(
                    "runs",
                    forgeCmd(action = "write", stepId = activeStep.id, taskIds = taskIds),
                )
            },
            secondaryLabel = if (hasOriginalSource) stringResource(R.string.forge_work_trial_original) else null,
            secondaryEnabled = canRunTrial,
            onSecondary = if (hasOriginalSource) {
                {
                    onCommand(
                        "runs",
                        forgeCmd(action = "write_original", stepId = activeStep.id, taskIds = taskIds),
                    )
                }
            } else null,
        )

        if (trialSteps.isNotEmpty()) {
            val grouped = remember(trialSteps) {
                trialSteps.groupBy { it.taskId ?: it.unitKey }
            }
            val taskMap = remember(draft.tasks) { draft.tasks.associateBy { it.id } }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                grouped.forEach { (taskId, taskSteps) ->
                    val taskTitle = taskMap[taskId]?.title?.ifBlank { taskMap[taskId]?.prompt?.take(28) }
                        ?: taskId.take(12)
                    val latestCandidateWrite = taskSteps.lastOrNull {
                        it.kind != "write_original" && (it.source == null || it.source == 0)
                    }
                    val latestOriginalWrite = taskSteps.lastOrNull {
                        it.kind == "write_original" || (it.source != null && it.source > 0)
                    }
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = colors.surface,
                        border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.65f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(9.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = taskTitle,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                FilledTonalButton(
                                    onClick = {
                                        onCommand(
                                            "runs",
                                            forgeCmd(
                                                action = "rewrite",
                                                stepId = activeStep.id,
                                                taskIds = listOf(taskId),
                                            ),
                                        )
                                    },
                                    enabled = !busy && activeStep.status == "done" && taskId in taskMap,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 3.dp),
                                ) {
                                    Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(13.dp))
                                    Spacer(Modifier.width(3.dp))
                                    Text(stringResource(R.string.forge_work_trial_rewrite), style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            if (latestOriginalWrite != null) {
                                ForgeTrialPieceBlock(
                                    label = stringResource(R.string.forge_work_trial_original_label),
                                    step = latestOriginalWrite,
                                    stale = false,
                                )
                            }
                            if (latestCandidateWrite != null) {
                                val stale = activeStep.kind == "edit" && latestCandidateWrite.seq < activeStep.seq
                                ForgeTrialPieceBlock(
                                    label = stringResource(R.string.forge_work_trial_candidate_label),
                                    step = latestCandidateWrite,
                                    stale = stale,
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
internal fun ForgeTrialPieceBlock(
    label: String,
    step: ForgeStep,
    stale: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = colors.primary,
            )
            ForgeStatusBadge(status = step.status)
            if (stale) {
                CompactInlineTag(
                    text = stringResource(R.string.forge_work_stale_badge),
                    containerColor = colors.tertiaryContainer,
                    contentColor = colors.onTertiaryContainer,
                )
            }
        }
        val body = step.output?.text.orEmpty()
        if (body.isNotBlank()) {
            SelectionContainer {
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurface,
                )
            }
        }
        ForgeStepMetaNotices(step = step)
    }
}

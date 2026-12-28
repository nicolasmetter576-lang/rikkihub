package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillFormatRenderer
import me.rerere.rikkihub.data.distill.DistillListStyle
import me.rerere.rikkihub.data.distill.DistillOutputFormat
import me.rerere.rikkihub.data.distill.DistillParagraphSpacing
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.ForgeCommand
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgeItem
import me.rerere.rikkihub.data.distill.ForgePatch
import me.rerere.rikkihub.data.distill.ForgeStep
import me.rerere.rikkihub.data.distill.ForgeStyle
import me.rerere.rikkihub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.SwitchSize
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip

// ---- Local patch recomputation & visible Unicode code-point counting ----

private val MARKDOWN_PREFIX_REGEX = Regex("""^[ \t]*(?:#{1,6}[ \t]+|>[ \t]*|[-*+][ \t]+|[0-9]+\.[ \t]+)""")
private val MARKDOWN_INLINE_MARKER_REGEX = Regex("""(\*\*|__|~~|`)""")

/**
 * Counts visible characters in block bodies using Unicode code points,
 * skipping outer headings, whitespace, and Markdown syntax markers while preserving prose punctuation.
 */
internal fun countVisibleStyleChars(blocks: List<DistillBlock>): Int {
    var total = 0
    for (block in blocks) {
        if (!block.enabled) continue
        for (rawLine in block.content.lineSequence()) {
            val strippedPrefix = MARKDOWN_PREFIX_REGEX.replace(rawLine, "")
            val strippedInline = MARKDOWN_INLINE_MARKER_REGEX.replace(strippedPrefix, "")
            val cleaned = buildString(strippedInline.length) {
                for (ch in strippedInline) {
                    if (!ch.isWhitespace()) append(ch)
                }
            }
            if (cleaned.isNotEmpty()) {
                total += cleaned.codePointCount(0, cleaned.length)
            }
        }
    }
    return total
}

/**
 * Locally recomputes blocks by applying non-overlapping patches from selected groups
 * in reverse UTF-16 offset order on the original baseline.
 */
internal fun applyForgePatchesLocally(
    original: ForgeStyle,
    items: List<ForgeItem>,
    selectedIds: Set<String>,
): List<DistillBlock> {
    val patchesByBlock = mutableMapOf<String, MutableList<ForgePatch>>()
    for (item in items) {
        if (item.id !in selectedIds) continue
        for (patch in item.patches) {
            patchesByBlock.getOrPut(patch.blockId) { mutableListOf() }.add(patch)
        }
    }
    return original.blocks.map { block ->
        val rawPatches = patchesByBlock[block.id].orEmpty()
        if (rawPatches.isEmpty()) return@map block
        val text = block.content
        val valid = rawPatches
            .filter { it.start in 0..text.length && it.end in it.start..text.length }
            .sortedWith(compareBy<ForgePatch> { it.start }.thenBy { it.end })
        // Keep only non-overlapping intervals
        val nonOverlapping = mutableListOf<ForgePatch>()
        var lastEnd = -1
        for (patch in valid) {
            if (patch.start >= lastEnd) {
                nonOverlapping.add(patch)
                lastEnd = patch.end
            }
        }
        val sb = StringBuilder(text)
        for (patch in nonOverlapping.asReversed()) {
            sb.replace(patch.start, patch.end, patch.after)
        }
        block.copy(content = sb.toString())
    }
}

private fun defaultAdoptedGroupIds(items: List<ForgeItem>): Set<String> =
    items.filter { item ->
        val preserve = item.details["preserve"]?.lowercase()
        val defaultChoice = item.details["default"]?.lowercase()
        preserve != "true" && defaultChoice != "keep"
    }.map { it.id }.toSet()

// ---- Condense (精炼) ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeCondenseWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onTrial: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val reviseSteps = remember(steps) {
        steps.filter { it.kind == "revise" && it.output != null }
    }
    var selectedRevStepId by remember(reviseSteps.lastOrNull()?.id) {
        mutableStateOf(reviseSteps.lastOrNull()?.id)
    }
    val activeRevStep = reviseSteps.firstOrNull { it.id == selectedRevStepId } ?: reviseSteps.lastOrNull()

    // 1. Source style + pre-marks (delete / keep / lock)
    ForgeSourcesSection(
        title = stringResource(R.string.forge_work_source_single_title),
        sources = draft.sources,
        styles = styles,
        allowMultiple = false,
        onSourcesChange = { onChange(draft.copy(sources = it)) },
    )

    ForgeMarksSection(
        title = stringResource(R.string.forge_work_marks_title),
        source = draft.sources.firstOrNull(),
        marks = draft.marks,
        allowedKinds = listOf("delete", "keep", "lock"),
        onMarksChange = { onChange(draft.copy(marks = it)) },
    )

    ForgeSectionCard {
        OutlinedTextField(
            value = draft.direction,
            onValueChange = { onChange(draft.copy(direction = it)) },
            placeholder = { Text(stringResource(R.string.forge_work_condense_note_hint)) },
            minLines = 1,
            maxLines = 3,
            modifier = Modifier.fillMaxWidth(),
        )
        ForgeActionBar(
            primaryLabel = stringResource(R.string.forge_work_condense_run),
            primaryEnabled = draft.sources.isNotEmpty(),
            busy = busy,
            estimateText = if (draft.sources.isNotEmpty()) stringResource(R.string.forge_work_request_single) else null,
            onPreview = { onCommand("preview", forgeCmd(action = "revise")) },
            onPrimary = { onCommand("runs", forgeCmd(action = "revise")) },
        )
    }

    // 2. Selective local recovery & Markdown preview
    val groupItems = remember(activeRevStep) {
        activeRevStep?.output?.items?.filter { it.kind == "group" }.orEmpty()
    }
    if (activeRevStep != null && groupItems.isNotEmpty()) {
        val defaults = remember(activeRevStep.id, groupItems) { defaultAdoptedGroupIds(groupItems) }
        var selectedIds by remember(activeRevStep.id) { mutableStateOf(defaults) }
        var previewMode by remember(activeRevStep.id) { mutableIntStateOf(0) } // 0=rendered, 1=markdown, 2=original
        var originalFormat by remember(activeRevStep.id) { mutableStateOf(false) }

        val baseline = activeRevStep.original
        val previewBlocks = remember(baseline, activeRevStep.output?.style, groupItems, selectedIds) {
            if (baseline != null) {
                applyForgePatchesLocally(baseline, groupItems, selectedIds)
            } else {
                activeRevStep.output?.style?.blocks.orEmpty()
            }
        }
        val origChars = remember(baseline) {
            if (baseline != null) countVisibleStyleChars(baseline.blocks) else 0
        }
        val nextChars = remember(previewBlocks) {
            countVisibleStyleChars(previewBlocks)
        }
        val delta = nextChars - origChars

        val effectiveFormat = remember(baseline, activeRevStep.output?.style, originalFormat) {
            val baseFmt = baseline?.format ?: activeRevStep.output?.style?.format ?: DistillOutputFormat()
            if (originalFormat) {
                baseFmt
            } else {
                baseFmt.copy(
                    listStyle = DistillListStyle.PRESERVE,
                    paragraphSpacing = DistillParagraphSpacing.PRESERVE,
                )
            }
        }

        ForgeSectionCard(highlighted = true) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.forge_work_condense_groups_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                ForgeStatusBadge(status = activeRevStep.status)
            }

            ForgeStepSelectorBar(
                steps = reviseSteps,
                selectedStepId = activeRevStep.id,
                onSelect = { selectedRevStepId = it },
                labelRes = R.string.forge_work_round_label,
            )
            ForgeStepMetaNotices(step = activeRevStep)

            // Group list with local restore/adopt toggle
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                groupItems.forEach { item ->
                    val adopted = item.id in selectedIds
                    val isWholeGroup = item.patches.size > 1 ||
                        item.details["whole_block"] == "true" ||
                        item.details["granularity"] == "block" ||
                        item.details["mergedOverlap"] == "true"
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = colors.surface,
                        border = BorderStroke(
                            width = if (adopted) 0.7.dp else 0.5.dp,
                            color = if (adopted) colors.primary.copy(alpha = 0.45f) else colors.outlineVariant.copy(alpha = 0.6f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(9.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = item.title.ifBlank { item.reason.take(28) },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                if (isWholeGroup) {
                                    CompactInlineTag(
                                        text = stringResource(R.string.forge_work_condense_whole_group),
                                        containerColor = colors.secondaryContainer,
                                        contentColor = colors.onSecondaryContainer,
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        selectedIds = if (adopted) selectedIds - item.id else selectedIds + item.id
                                    },
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 3.dp),
                                ) {
                                    Text(
                                        text = stringResource(
                                            if (adopted) R.string.forge_work_condense_restore
                                            else R.string.forge_work_condense_adopt_cut,
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                            if (item.reason.isNotBlank()) {
                                Text(
                                    text = item.reason,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                            SelectionContainer {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    item.patches.forEach { patch ->
                                        if (patch.before.isNotBlank()) {
                                            Text(
                                                text = patch.before,
                                                style = MaterialTheme.typography.bodySmall.copy(
                                                    textDecoration = if (adopted) TextDecoration.LineThrough else TextDecoration.None,
                                                ),
                                                color = if (adopted) colors.error else colors.onSurface,
                                            )
                                        }
                                        if (adopted && patch.after.isNotBlank()) {
                                            Text(
                                                text = patch.after,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = colors.primary,
                                            )
                                        }
                                    }
                                }
                            }
                            ForgeItemDetailsBlock(
                                item = item,
                                excludeKeys = setOf("preserve", "default", "whole_block"),
                            )
                        }
                    }
                }
            }

            // Net visible character count delta
            if (baseline != null) {
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = when {
                            delta < 0 -> stringResource(R.string.forge_work_condense_net_reduce, -delta)
                            delta > 0 -> stringResource(R.string.forge_work_condense_net_increase, delta)
                            else -> stringResource(R.string.forge_work_condense_net_same)
                        },
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = if (delta <= 0) colors.primary else colors.tertiary,
                    )
                    Text(
                        text = stringResource(R.string.forge_work_condense_char_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }

            // View switcher: Condensed (rendered) / Markdown (raw) / Original
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CliChoiceChip(
                    label = stringResource(R.string.forge_work_condense_view_rendered),
                    selected = previewMode == 0,
                    onClick = { previewMode = 0 },
                )
                CliChoiceChip(
                    label = stringResource(R.string.forge_work_condense_view_markdown),
                    selected = previewMode == 1,
                    onClick = { previewMode = 1 },
                )
                if (baseline != null) {
                    CliChoiceChip(
                        label = stringResource(R.string.forge_work_condense_view_original),
                        selected = previewMode == 2,
                        onClick = { previewMode = 2 },
                    )
                }
            }

            val shownBlocks = if (previewMode == 2 && baseline != null) baseline.blocks else previewBlocks
            val previewText = remember(shownBlocks, effectiveFormat, previewMode, baseline) {
                val fmt = if (previewMode == 2 && baseline != null) baseline.format else effectiveFormat
                DistillFormatRenderer.renderAssistantPreview(
                    blocks = shownBlocks.map { it.toFormatInput() },
                    outputFormat = fmt,
                ).combinedText
            }
            Surface(
                shape = MaterialTheme.shapes.extraSmall,
                color = colors.surface,
                border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                SelectionContainer {
                    if (previewMode == 0) {
                        MarkdownBlock(
                            content = previewText,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                        )
                    } else {
                        Text(
                            text = previewText,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                        )
                    }
                }
            }

            // Restore original layout switch
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.forge_work_condense_original_format),
                    style = MaterialTheme.typography.bodySmall,
                )
                Switch(
                    checked = originalFormat,
                    onCheckedChange = { originalFormat = it },
                    size = SwitchSize.Small,
                    contentDescription = stringResource(R.string.forge_work_condense_original_format),
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TextButton(
                    onClick = { selectedIds = defaults },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(stringResource(R.string.forge_work_condense_restore_defaults), style = MaterialTheme.typography.labelMedium)
                }
                Button(
                    onClick = {
                        onCommand(
                            "draft",
                            forgeCmd(
                                action = "apply",
                                stepId = activeRevStep.id,
                                itemIds = selectedIds.toList(),
                                originalFormat = originalFormat,
                            ),
                        )
                    },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(stringResource(R.string.forge_work_condense_apply), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }

    // 3. Result, Edit, Trial & Save
    ForgeResultSection(
        method = "condense",
        draft = draft,
        onChange = onChange,
        steps = steps,
        busy = busy,
        onCommand = onCommand,
        onTrial = onTrial,
    )
}

// ---- Generalize (化炼) ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeGeneralizeWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onTrial: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val reviseSteps = remember(steps) {
        steps.filter { it.kind == "revise" && it.output != null }
    }
    var selectedRevStepId by remember(reviseSteps.lastOrNull()?.id) {
        mutableStateOf(reviseSteps.lastOrNull()?.id)
    }
    val activeRevStep = reviseSteps.firstOrNull { it.id == selectedRevStepId } ?: reviseSteps.lastOrNull()

    ForgeSourcesSection(
        title = stringResource(R.string.forge_work_source_single_title),
        sources = draft.sources,
        styles = styles,
        allowMultiple = false,
        onSourcesChange = { onChange(draft.copy(sources = it)) },
    )

    ForgeMarksSection(
        title = stringResource(R.string.forge_work_locks_title),
        source = draft.sources.firstOrNull(),
        marks = draft.marks,
        allowedKinds = listOf("lock"),
        onMarksChange = { onChange(draft.copy(marks = it)) },
    )

    ForgeSectionCard {
        OutlinedTextField(
            value = draft.direction,
            onValueChange = { onChange(draft.copy(direction = it)) },
            placeholder = { Text(stringResource(R.string.forge_work_generalize_note_hint)) },
            minLines = 1,
            maxLines = 3,
            modifier = Modifier.fillMaxWidth(),
        )
        ForgeActionBar(
            primaryLabel = stringResource(R.string.forge_work_generalize_run),
            primaryEnabled = draft.sources.isNotEmpty(),
            busy = busy,
            estimateText = if (draft.sources.isNotEmpty()) stringResource(R.string.forge_work_request_single) else null,
            onPreview = { onCommand("preview", forgeCmd(action = "revise")) },
            onPrimary = { onCommand("runs", forgeCmd(action = "revise")) },
        )
    }

    if (activeRevStep != null) {
        val depItems = remember(activeRevStep) {
            activeRevStep.output?.items?.filter { it.kind == "dependency" }.orEmpty()
        }
        val defaultIds = remember(activeRevStep.id, depItems) { defaultAdoptedGroupIds(depItems) }
        var selectedIds by remember(activeRevStep.id) { mutableStateOf(defaultIds) }

        ForgeSectionCard(highlighted = true) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.forge_work_generalize_deps_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                ForgeStatusBadge(status = activeRevStep.status)
            }
            ForgeStepSelectorBar(
                steps = reviseSteps,
                selectedStepId = activeRevStep.id,
                onSelect = { selectedRevStepId = it },
                labelRes = R.string.forge_work_round_label,
            )
            ForgeStepMetaNotices(step = activeRevStep)

            if (depItems.isEmpty()) {
                Text(
                    text = stringResource(R.string.forge_work_generalize_no_deps),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    depItems.forEach { item ->
                        val abstracted = item.id in selectedIds
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = colors.surface,
                            border = BorderStroke(
                                width = if (abstracted) 0.8.dp else 0.5.dp,
                                color = if (abstracted) colors.primary.copy(alpha = 0.5f) else colors.outlineVariant.copy(alpha = 0.6f),
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(9.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = item.title.ifBlank { item.kind },
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                SelectionContainer {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        val origQuotes = item.patches.mapNotNull { it.before.takeIf { s -> s.isNotBlank() } }
                                            .ifEmpty { item.evidence.mapNotNull { it.quote.takeIf { s -> s.isNotBlank() } } }
                                        origQuotes.forEach { q ->
                                            Text(
                                                text = q,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (abstracted) colors.onSurfaceVariant else colors.onSurface,
                                            )
                                        }
                                        if (item.reason.isNotBlank()) {
                                            Text(
                                                text = item.reason,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.onSurfaceVariant,
                                            )
                                        }
                                        val abstractedTexts = item.patches.mapNotNull { it.after.takeIf { s -> s.isNotBlank() } }
                                            .ifEmpty { listOfNotNull(item.proposal.takeIf { it.isNotBlank() }) }
                                        abstractedTexts.forEach { rep ->
                                            Text(
                                                text = "→ $rep",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (abstracted) colors.primary else colors.onSurfaceVariant,
                                            )
                                        }
                                        ForgeItemDetailsBlock(
                                            item = item,
                                            excludeKeys = setOf("preserve", "default", "before", "after"),
                                        )
                                    }
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    CliChoiceChip(
                                        label = stringResource(R.string.forge_work_generalize_extract),
                                        selected = abstracted,
                                        onClick = { selectedIds = selectedIds + item.id },
                                    )
                                    CliChoiceChip(
                                        label = stringResource(R.string.forge_work_generalize_keep_orig),
                                        selected = !abstracted,
                                        onClick = { selectedIds = selectedIds - item.id },
                                    )
                                }
                            }
                        }
                    }
                }

                Button(
                    onClick = {
                        onCommand(
                            "draft",
                            forgeCmd(
                                action = "apply",
                                stepId = activeRevStep.id,
                                itemIds = selectedIds.toList(),
                            ),
                        )
                    },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(stringResource(R.string.forge_work_generalize_apply), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }

    ForgeResultSection(
        method = "generalize",
        draft = draft,
        onChange = onChange,
        steps = steps,
        busy = busy,
        onCommand = onCommand,
        onTrial = onTrial,
        trialTabLabelRes = R.string.forge_work_generalize_trial_tab,
    )
}

// ---- Branch (衍炼) ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeBranchWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onTrial: (String) -> Unit,
) {
    val quickDirs = listOf(
        stringResource(R.string.forge_work_branch_quick_1),
        stringResource(R.string.forge_work_branch_quick_2),
        stringResource(R.string.forge_work_branch_quick_3),
    )

    ForgeSourcesSection(
        title = stringResource(R.string.forge_work_source_mother_title),
        sources = draft.sources,
        styles = styles,
        allowMultiple = false,
        onSourcesChange = { onChange(draft.copy(sources = it)) },
    )

    ForgeNoticeBanner(text = stringResource(R.string.forge_work_branch_mother_note))

    ForgeSectionCard {
        Text(
            text = stringResource(R.string.forge_work_branch_keep_label),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
        )
        OutlinedTextField(
            value = draft.keep,
            onValueChange = { onChange(draft.copy(keep = it)) },
            placeholder = { Text(stringResource(R.string.forge_work_branch_keep_hint)) },
            minLines = 1,
            maxLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )

        Text(
            text = stringResource(R.string.forge_work_branch_direction_label),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
        )
        OutlinedTextField(
            value = draft.direction,
            onValueChange = { onChange(draft.copy(direction = it)) },
            placeholder = { Text(stringResource(R.string.forge_work_branch_direction_hint)) },
            minLines = 2,
            maxLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            quickDirs.forEach { preset ->
                CliChoiceChip(
                    label = preset,
                    selected = draft.direction.trim() == preset,
                    onClick = { onChange(draft.copy(direction = preset)) },
                )
            }
        }
    }

    // Literal locks kept separate from semantic keep constraints
    ForgeMarksSection(
        title = stringResource(R.string.forge_work_locks_title),
        source = draft.sources.firstOrNull(),
        marks = draft.marks,
        allowedKinds = listOf("lock"),
        onMarksChange = { onChange(draft.copy(marks = it)) },
    )

    val canBranch = draft.sources.isNotEmpty() && draft.direction.isNotBlank()
    ForgeSectionCard {
        ForgeActionBar(
            primaryLabel = stringResource(R.string.forge_work_branch_run),
            primaryEnabled = canBranch,
            busy = busy,
            estimateText = if (canBranch) stringResource(R.string.forge_work_request_single) else null,
            onPreview = { onCommand("preview", forgeCmd(action = "revise")) },
            onPrimary = { onCommand("runs", forgeCmd(action = "revise")) },
        )
    }

    ForgeResultSection(
        method = "branch",
        draft = draft,
        onChange = onChange,
        steps = steps,
        busy = busy,
        onCommand = onCommand,
        onTrial = onTrial,
        saveButtonLabelRes = R.string.forge_work_branch_save,
    )
}

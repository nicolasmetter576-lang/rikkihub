package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Fire
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.ForgeChoice
import me.rerere.rikkihub.data.distill.ForgeCommand
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgeItem
import me.rerere.rikkihub.data.distill.ForgeSource
import me.rerere.rikkihub.data.distill.ForgeStep
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon

// ---- Blend (合炼) ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeBlendWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onFreeBlend: () -> Unit,
    onTrial: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val analysisSteps = remember(steps) {
        steps.filter { it.kind == "analyze_blend" && it.output != null }
    }
    val activeAnalysis = remember(steps, draft.analysisId) {
        steps.resolveActiveAnalysis(draft, setOf("analyze_blend"))
    }
    val proseSteps = remember(steps) {
        steps.filter { it.kind == "extract_prose" && it.output != null }
    }

    // 1. Primary-blend header + quick switch to legacy Free Blend furnace
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CliChoiceChip(
            label = stringResource(R.string.forge_work_blend_primary_mode),
            selected = true,
            onClick = {},
        )
        OutlinedButton(
            onClick = onFreeBlend,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Icon(HugeIcons.Fire, null, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.forge_work_blend_free_mode), style = MaterialTheme.typography.labelMedium)
        }
    }

    // 2. Materials (index 0 = primary style, followed by additional styles / prose / prompts / books)
    ForgeSourcesSection(
        title = stringResource(R.string.forge_work_sources_title),
        sources = draft.sources,
        styles = styles,
        allowMultiple = true,
        allowProse = true,
        allowPrompt = true,
        allowText = true,
        allowBookMaterial = true,
        showPrimaryBadge = true,
        showSourceNumber = true,
        onSourcesChange = { onChange(draft.copy(sources = it)) },
    )

    ForgeMarksSection(
        title = stringResource(R.string.forge_work_locks_title),
        source = draft.sources.firstOrNull { it.kind == "style" },
        marks = draft.marks,
        allowedKinds = listOf("lock"),
        onMarksChange = { onChange(draft.copy(marks = it)) },
    )

    ForgeTemplatePickerRow(
        selectedTemplateId = draft.templateId,
        onSelect = { onChange(draft.copy(templateId = it)) },
    )

    // 3. Step 1: Analyze conflicts
    val canAnalyze = draft.sources.size >= 2
    ForgeSectionCard {
        OutlinedTextField(
            value = draft.direction,
            onValueChange = { onChange(draft.copy(direction = it)) },
            placeholder = { Text(stringResource(R.string.forge_work_blend_note_hint)) },
            minLines = 1,
            maxLines = 3,
            modifier = Modifier.fillMaxWidth(),
        )
        val proseCount = draft.sources.count { it.kind == "prose" }
        val estCount = (if (proseCount > 0) proseCount + 1 else 1)
        ForgeActionBar(
            primaryLabel = stringResource(R.string.forge_work_blend_analyze),
            primaryEnabled = canAnalyze,
            busy = busy,
            estimateText = if (canAnalyze) stringResource(R.string.forge_work_request_estimate, estCount) else null,
            onPreview = { onCommand("preview", forgeCmd(action = "analyze_blend")) },
            onPrimary = { onCommand("runs", forgeCmd(action = "analyze_blend")) },
        )
    }

    // Extracted prose summary (if any)
    val latestProse = proseSteps.lastOrNull()
    if (latestProse != null) {
        ForgeCollapsibleSection(
            title = stringResource(R.string.forge_work_blend_prose_extracted),
            summary = latestProse.output?.style?.blocks?.size?.let { "$it" },
            defaultExpanded = false,
        ) {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    val proseText = latestProse.output?.style?.let { renderForgeStyleText(it) }
                        ?: latestProse.output?.text.orEmpty()
                    if (proseText.isNotBlank()) {
                        Text(text = proseText, style = MaterialTheme.typography.bodySmall)
                    }
                    latestProse.output?.items.orEmpty().forEach { item ->
                        Text(
                            text = "• ${item.title}: ${item.reason}",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    // 4. Step 2: Conflict review & explicit user decisions
    if (activeAnalysis != null) {
        val allItems = activeAnalysis.output?.items.orEmpty()
        val majors = remember(allItems) { allItems.filter { it.kind == "major" } }
        val minors = remember(allItems) { allItems.filter { it.kind == "minor" } }
        val compatibles = remember(allItems) { allItems.filter { it.kind == "compatible" } }
        val unassigned = remember(allItems) { allItems.filter { it.kind == "unassigned" } }

        val multipleAnalyses = analysisSteps.size > 1

        fun findChoice(itemId: String): ForgeChoice? =
            draft.choices.firstOrNull { it.id == itemId && it.stepId == activeAnalysis.id }
                ?: if (!multipleAnalyses) {
                    draft.choices.firstOrNull { it.id == itemId && it.stepId == null }
                } else {
                    null
                }

        fun updateChoice(itemId: String, choiceKind: String, comment: String = "") {
            val others = draft.choices.filterNot {
                it.id == itemId && (it.stepId == activeAnalysis.id || (!multipleAnalyses && it.stepId == null))
            }
            onChange(
                draft.copy(
                    choices = others + ForgeChoice(
                        id = itemId,
                        choice = choiceKind,
                        comment = comment,
                        stepId = activeAnalysis.id,
                    ),
                ),
            )
        }

        val unresolvedMajorCount = majors.count { item ->
            val c = findChoice(item.id)
            c == null || (c.choice == "custom" && c.comment.isBlank())
        }

        ForgeSectionCard(highlighted = majors.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.forge_work_blend_major_title, majors.size),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                ForgeStatusBadge(status = activeAnalysis.status)
            }
            ForgeStepSelectorBar(
                steps = analysisSteps,
                selectedStepId = activeAnalysis.id,
                onSelect = { onChange(draft.copy(analysisId = it)) },
                labelRes = R.string.forge_work_round_label,
            )
            ForgeStepMetaNotices(step = activeAnalysis)

            if (majors.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    majors.forEach { item ->
                        ForgeBlendIssueCard(
                            item = item,
                            sources = draft.sources,
                            styles = styles,
                            currentChoice = findChoice(item.id),
                            onChoose = { kind, comment -> updateChoice(item.id, kind, comment) },
                        )
                    }
                }
            }

            if (minors.isNotEmpty()) {
                ForgeCollapsibleSection(
                    title = stringResource(R.string.forge_work_blend_minor_title, minors.size),
                    defaultExpanded = false,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        minors.forEach { item ->
                            val provisional = item.details["provisionalChoice"]?.takeIf { it.isNotBlank() }
                            val effectiveChoice = findChoice(item.id)
                                ?: provisional?.let { ForgeChoice(id = item.id, choice = it, stepId = activeAnalysis.id) }
                            ForgeBlendIssueCard(
                                item = item,
                                sources = draft.sources,
                                styles = styles,
                                currentChoice = effectiveChoice,
                                onChoose = { kind, comment -> updateChoice(item.id, kind, comment) },
                            )
                        }
                    }
                }
            }

            if (compatibles.isNotEmpty()) {
                ForgeCollapsibleSection(
                    title = stringResource(R.string.forge_work_blend_compatible_title, compatibles.size),
                    defaultExpanded = false,
                ) {
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            compatibles.forEach { item ->
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = item.title,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    if (item.reason.isNotBlank()) {
                                        Text(
                                            text = item.reason,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (unassigned.isNotEmpty()) {
                ForgeCollapsibleSection(
                    title = stringResource(R.string.forge_work_blend_unassigned_title, unassigned.size),
                    defaultExpanded = false,
                ) {
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            unassigned.forEach { item ->
                                Text(
                                    text = "• ${item.title}${if (item.proposal.isNotBlank()) ": ${item.proposal}" else ""}",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            }

            if (unresolvedMajorCount > 0) {
                ForgeNoticeBanner(
                    text = stringResource(R.string.forge_work_blend_unresolved_hint, unresolvedMajorCount),
                    isWarning = true,
                )
            }

            ForgeActionBar(
                primaryLabel = stringResource(R.string.forge_work_blend_compose),
                primaryEnabled = unresolvedMajorCount == 0,
                busy = busy,
                estimateText = stringResource(R.string.forge_work_request_single),
                onPreview = { onCommand("preview", forgeCmd(action = "compose", stepId = activeAnalysis.id)) },
                onPrimary = { onCommand("runs", forgeCmd(action = "compose", stepId = activeAnalysis.id)) },
            )
        }
    }

    // 5. Result, Local Diff vs Model Explanation, Trial & Save
    ForgeResultSection(
        method = "blend",
        draft = draft,
        onChange = onChange,
        steps = steps,
        busy = busy,
        onCommand = onCommand,
        onTrial = onTrial,
        reportTabLabelRes = R.string.forge_work_blend_report_tab,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeBlendIssueCard(
    item: ForgeItem,
    sources: List<ForgeSource>,
    styles: List<DistillStyleSummary>,
    currentChoice: ForgeChoice?,
    onChoose: (choice: String, comment: String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = colors.surface,
        border = BorderStroke(
            width = if (currentChoice != null) 0.8.dp else 0.6.dp,
            color = if (currentChoice != null) colors.primary.copy(alpha = 0.55f) else colors.outlineVariant.copy(alpha = 0.7f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(9.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (item.reason.isNotBlank()) {
                Text(
                    text = item.reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }

            // Sides with prompt quotes & illustrative scene samples (explicitly labeled)
            if (item.evidence.isNotEmpty()) {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        item.evidence.forEach { ev ->
                            val srcObj = sources.getOrNull(ev.source - 1)
                            val srcName = if (srcObj != null) {
                                forgeSourceDisplayName(srcObj, styles)
                            } else {
                                stringResource(R.string.forge_work_source_index, ev.source)
                            }
                            Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = colors.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(7.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = srcName,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.primary,
                                        )
                                        if (ev.sample.isNotBlank()) {
                                            CompactInlineTag(
                                                text = stringResource(R.string.forge_work_blend_sample_badge),
                                                containerColor = colors.secondaryContainer,
                                                contentColor = colors.onSecondaryContainer,
                                            )
                                        }
                                    }
                                    if (ev.quote.isNotBlank()) {
                                        Text(
                                            text = ev.quote,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                    if (ev.sample.isNotBlank()) {
                                        Text(
                                            text = ev.sample,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            ForgeItemDetailsBlock(item = item)

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CliChoiceChip(
                    label = stringResource(R.string.forge_work_blend_choice_keep),
                    selected = currentChoice?.choice == "keep_primary",
                    onClick = { onChoose("keep_primary", currentChoice?.comment.orEmpty()) },
                )
                CliChoiceChip(
                    label = stringResource(R.string.forge_work_blend_choice_adopt),
                    selected = currentChoice?.choice == "adopt",
                    onClick = { onChoose("adopt", currentChoice?.comment.orEmpty()) },
                )
                CliChoiceChip(
                    label = stringResource(R.string.forge_work_blend_choice_custom),
                    selected = currentChoice?.choice == "custom",
                    onClick = { onChoose("custom", currentChoice?.comment.orEmpty()) },
                )
                CliChoiceChip(
                    label = stringResource(R.string.forge_work_blend_choice_skip),
                    selected = currentChoice?.choice == "skip",
                    onClick = { onChoose("skip", currentChoice?.comment.orEmpty()) },
                )
            }

            if (currentChoice?.choice == "custom") {
                OutlinedTextField(
                    value = currentChoice.comment,
                    onValueChange = { onChoose("custom", it) },
                    placeholder = { Text(stringResource(R.string.forge_work_blend_custom_hint)) },
                    minLines = 1,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

// ---- Compare (对炼) ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeCompareWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val compareSteps = remember(steps) {
        steps.filter { it.kind == "compare" && it.output != null }
    }
    val activeCompare = remember(steps, draft.analysisId) {
        steps.resolveActiveAnalysis(draft, setOf("compare"))
    }
    val writeSteps = remember(steps) {
        steps.filter { it.kind in setOf("write", "rewrite") }
    }

    var activeTab by remember { mutableIntStateOf(0) } // 0 = style analysis, 1 = controlled trial
    var selectedDimId by remember(activeCompare?.id) { mutableStateOf<String?>(null) }
    var transferIds by remember(activeCompare?.id) { mutableStateOf<Set<String>>(emptySet()) }

    // 1. Multi-style selector (ordered 1..N)
    ForgeSourcesSection(
        title = stringResource(R.string.forge_work_sources_title),
        sources = draft.sources,
        styles = styles,
        allowMultiple = true,
        showSourceNumber = true,
        onSourcesChange = { onChange(draft.copy(sources = it)) },
    )

    if (draft.sources.size < 2) {
        ForgeNoticeBanner(text = stringResource(R.string.forge_work_compare_need_two))
    }

    // Tab switcher between Style Analysis and Controlled Trial
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CliChoiceChip(
            label = stringResource(R.string.forge_work_compare_tab_analysis),
            selected = activeTab == 0,
            onClick = { activeTab = 0 },
        )
        CliChoiceChip(
            label = stringResource(R.string.forge_work_compare_tab_trial),
            selected = activeTab == 1,
            onClick = { activeTab = 1 },
        )
    }

    if (activeTab == 0) {
        ForgeSectionCard {
            OutlinedTextField(
                value = draft.direction,
                onValueChange = { onChange(draft.copy(direction = it)) },
                placeholder = { Text(stringResource(R.string.forge_work_compare_focus_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            ForgeActionBar(
                primaryLabel = stringResource(R.string.forge_work_compare_run),
                primaryEnabled = draft.sources.size >= 2,
                busy = busy,
                estimateText = if (draft.sources.size >= 2) stringResource(R.string.forge_work_request_single) else null,
                onPreview = { onCommand("preview", forgeCmd(action = "compare")) },
                onPrimary = { onCommand("runs", forgeCmd(action = "compare")) },
            )
        }

        if (activeCompare != null) {
            val dimensions = remember(activeCompare) {
                activeCompare.output?.items?.filter { it.kind == "dimension" }.orEmpty()
            }
            ForgeSectionCard(highlighted = true) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.forge_work_compare_tab_analysis),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    ForgeStatusBadge(status = activeCompare.status)
                }
                ForgeStepSelectorBar(
                    steps = compareSteps,
                    selectedStepId = activeCompare.id,
                    onSelect = { onChange(draft.copy(analysisId = it)) },
                    labelRes = R.string.forge_work_round_label,
                )
                ForgeStepMetaNotices(step = activeCompare)

                if (dimensions.size > 1) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        CliChoiceChip(
                            label = stringResource(R.string.forge_work_compare_all_dims),
                            selected = selectedDimId == null,
                            onClick = { selectedDimId = null },
                        )
                        dimensions.forEach { dim ->
                            CliChoiceChip(
                                label = dim.title,
                                selected = selectedDimId == dim.id,
                                onClick = { selectedDimId = dim.id },
                            )
                        }
                    }
                }

                if (dimensions.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.forge_work_compare_transfer_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }

                val shownDims = if (selectedDimId == null) dimensions else dimensions.filter { it.id == selectedDimId }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    shownDims.forEach { dim ->
                        val checked = dim.id in transferIds
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = colors.surface,
                            border = BorderStroke(
                                width = if (checked) 0.8.dp else 0.5.dp,
                                color = if (checked) colors.primary.copy(alpha = 0.55f) else colors.outlineVariant.copy(alpha = 0.65f),
                            ),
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
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = {
                                            transferIds = if (checked) transferIds - dim.id else transferIds + dim.id
                                        },
                                    )
                                    Text(
                                        text = dim.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(
                                        onClick = {
                                            onCommand(
                                                "transfer",
                                                forgeCmd(stepId = activeCompare.id, itemIds = listOf(dim.id)),
                                            )
                                        },
                                        enabled = !busy,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.forge_work_compare_send_blend),
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                        Spacer(Modifier.width(2.dp))
                                        Icon(HugeIcons.ArrowRight01, null, modifier = Modifier.size(13.dp))
                                    }
                                }

                                // Details: common / differences / conflicts / unique
                                ForgeItemDetailsBlock(item = dim)

                                // Per-source evidence for sources 1..N (missing explicitly labeled "Not covered")
                                SelectionContainer {
                                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                        val bySource = dim.evidence.groupBy { it.source }
                                        val sourceCount = maxOf(draft.sources.size, bySource.keys.maxOrNull() ?: 0)
                                        for (srcIdx in 1..sourceCount) {
                                            val srcObj = draft.sources.getOrNull(srcIdx - 1)
                                            val srcLabel = if (srcObj != null) {
                                                forgeSourceDisplayName(srcObj, styles)
                                            } else {
                                                stringResource(R.string.forge_work_source_index, srcIdx)
                                            }
                                            val obsList = bySource[srcIdx].orEmpty()
                                            Surface(
                                                shape = MaterialTheme.shapes.extraSmall,
                                                color = colors.surfaceContainerLow,
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Column(
                                                    modifier = Modifier.padding(7.dp),
                                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                                ) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                    ) {
                                                        Text(
                                                            text = "$srcIdx. $srcLabel",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            fontWeight = FontWeight.SemiBold,
                                                            color = colors.primary,
                                                        )
                                                        if (obsList.isEmpty()) {
                                                            CompactInlineTag(
                                                                text = stringResource(R.string.forge_work_not_covered),
                                                                containerColor = colors.surfaceContainerHighest,
                                                                contentColor = colors.onSurfaceVariant,
                                                            )
                                                        }
                                                    }
                                                    obsList.forEach { ev ->
                                                        if (ev.finding.isNotBlank()) {
                                                            Text(text = ev.finding, style = MaterialTheme.typography.bodySmall)
                                                        }
                                                        if (ev.quote.isNotBlank()) {
                                                            Text(
                                                                text = "“${ev.quote}”",
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = colors.onSurfaceVariant,
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (transferIds.isNotEmpty()) {
                    FilledTonalButton(
                        onClick = {
                            onCommand(
                                "transfer",
                                forgeCmd(stepId = activeCompare.id, itemIds = transferIds.toList()),
                            )
                        },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.forge_work_compare_send_selected, transferIds.size),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    } else {
        // Controlled same-task trial tab (separate from style analysis report)
        ForgeTaskSection(
            draft = draft,
            onChange = onChange,
            styleIdForBank = draft.sources.firstOrNull { it.kind == "style" }?.styleId?.takeIf { it.isNotBlank() },
            showIdentityConfig = true,
            compactDefault = false,
        )

        val n = draft.sources.size
        val q = draft.tasks.size
        val canWrite = n >= 2 && q > 0
        ForgeSectionCard {
            ForgeActionBar(
                primaryLabel = stringResource(R.string.forge_work_compare_write_run),
                primaryEnabled = canWrite,
                busy = busy,
                estimateText = if (canWrite) {
                    stringResource(R.string.forge_work_compare_write_estimate, n, q, n * q)
                } else null,
                onPreview = {
                    onCommand("preview", forgeCmd(action = "write", taskIds = draft.tasks.map { it.id }))
                },
                onPrimary = {
                    onCommand("runs", forgeCmd(action = "write", taskIds = draft.tasks.map { it.id }))
                },
            )
        }

        if (writeSteps.isNotEmpty()) {
            val taskMap = remember(draft.tasks) { draft.tasks.associateBy { it.id } }
            val byTask = remember(writeSteps) { writeSteps.groupBy { it.taskId ?: it.unitKey } }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                byTask.forEach { (taskId, taskSteps) ->
                    val title = taskMap[taskId]?.title?.ifBlank { taskMap[taskId]?.prompt?.take(28) }
                        ?: taskId.take(12)
                    ForgeSectionCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = {
                                    onCommand("runs", forgeCmd(action = "rewrite", taskIds = listOf(taskId)))
                                },
                                enabled = !busy && taskId in taskMap,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(13.dp))
                                Spacer(Modifier.width(3.dp))
                                Text(stringResource(R.string.forge_work_compare_rewrite), style = MaterialTheme.typography.labelSmall)
                            }
                        }

                        // Group by 1-based source index in fixed order
                        val latestBySource = taskSteps
                            .groupBy { it.source ?: 1 }
                            .mapValues { (_, list) -> list.last() }
                            .toSortedMap()
                        latestBySource.forEach { (srcIdx, step) ->
                            val srcObj = draft.sources.getOrNull(srcIdx - 1)
                            val label = if (srcObj != null) {
                                "$srcIdx. ${forgeSourceDisplayName(srcObj, styles)}"
                            } else {
                                stringResource(R.string.forge_work_source_index, srcIdx)
                            }
                            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.4f))
                            ForgeTrialPieceBlock(label = label, step = step, stale = false)
                        }
                    }
                }
            }
        }
    }
}

// ---- Temper (淬炼) ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeTemperWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onTrial: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val primaryStyleId = draft.sources.firstOrNull { it.kind == "style" }?.styleId?.takeIf { it.isNotBlank() }

    val genTaskSteps = remember(steps) {
        steps.filter { it.kind == "generate_tasks" && !it.output?.tasks.isNullOrEmpty() }
    }
    val writeSteps = remember(steps) {
        steps.filter { it.kind in setOf("write", "rewrite") }
    }
    val diagnoseSteps = remember(steps) {
        steps.filter { it.kind == "diagnose" && it.output != null }
    }
    val activeDiagnose = remember(steps, draft.analysisId) {
        steps.resolveActiveAnalysis(draft, setOf("diagnose"))
    }
    val retestAnchorStep = remember(steps) {
        steps.lastOrNull { it.kind == "revise_and_retest" }
    }

    // 1. Source style + locks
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

    // 2. Challenge tasks + AI task generation
    ForgeTaskSection(
        draft = draft,
        onChange = onChange,
        styleIdForBank = primaryStyleId,
        showIdentityConfig = true,
        compactDefault = false,
    )

    ForgeSectionCard {
        val latestGen = genTaskSteps.lastOrNull()
        val generatedTasks = latestGen?.output?.tasks.orEmpty()
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(
                onClick = { onCommand("preview", forgeCmd(action = "generate_tasks")) },
                enabled = draft.sources.isNotEmpty() && !busy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = "${stringResource(R.string.forge_work_preview)} · ${stringResource(R.string.forge_work_temper_gen_tasks)}",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            FilledTonalButton(
                onClick = { onCommand("runs", forgeCmd(action = "generate_tasks")) },
                enabled = draft.sources.isNotEmpty() && !busy,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.forge_work_temper_gen_tasks), style = MaterialTheme.typography.labelMedium)
            }
            if (generatedTasks.isNotEmpty()) {
                OutlinedButton(
                    onClick = {
                        val existingIds = draft.tasks.map { it.id }.toSet()
                        val toAdd = generatedTasks.filterNot { it.id in existingIds }
                        onChange(draft.copy(tasks = draft.tasks + toAdd))
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = stringResource(R.string.forge_work_temper_load_generated, generatedTasks.size),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }

        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))

        // Stage 1: Write + auto diagnose (+ optional manual diagnose supplement)
        val canWrite = draft.sources.isNotEmpty() && draft.tasks.isNotEmpty()
        val hasCompletedWrites = writeSteps.any { it.status == "done" }
        ForgeActionBar(
            primaryLabel = stringResource(R.string.forge_work_temper_write_run),
            primaryEnabled = canWrite,
            busy = busy,
            estimateText = if (canWrite) {
                stringResource(R.string.forge_work_request_estimate, draft.tasks.size + 1)
            } else null,
            onPreview = {
                onCommand("preview", forgeCmd(action = "write", taskIds = draft.tasks.map { it.id }))
            },
            onPrimary = {
                onCommand("runs", forgeCmd(action = "write", taskIds = draft.tasks.map { it.id }))
            },
            secondaryLabel = if (hasCompletedWrites) stringResource(R.string.forge_work_temper_diagnose_run) else null,
            secondaryEnabled = hasCompletedWrites,
            onSecondary = if (hasCompletedWrites) {
                { onCommand("runs", forgeCmd(action = "diagnose")) }
            } else null,
        )
    }

    // 3. Stage 2: Diagnosis report & mandatory user approval gate
    if (activeDiagnose != null) {
        val findings = remember(activeDiagnose) {
            activeDiagnose.output?.items?.filter { it.kind == "finding" }.orEmpty()
        }
        var approvedIds by remember(activeDiagnose.id) { mutableStateOf<Set<String>>(emptySet()) }
        val taskIdList = remember(draft.tasks) { draft.tasks.map { it.id } }
        var retestTaskIds by remember(activeDiagnose.id, taskIdList) {
            mutableStateOf(taskIdList.toSet())
        }

        ForgeSectionCard(highlighted = true) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.forge_work_temper_findings_title, findings.size),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                ForgeStatusBadge(status = activeDiagnose.status)
            }
            ForgeStepSelectorBar(
                steps = diagnoseSteps,
                selectedStepId = activeDiagnose.id,
                onSelect = { onChange(draft.copy(analysisId = it)) },
                labelRes = R.string.forge_work_round_label,
            )
            ForgeStepMetaNotices(step = activeDiagnose)

            if (findings.isEmpty()) {
                Text(
                    text = stringResource(R.string.forge_work_temper_no_findings),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TextButton(
                        onClick = { approvedIds = findings.map { it.id }.toSet() },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(stringResource(R.string.forge_work_select_all), style = MaterialTheme.typography.labelSmall)
                    }
                    TextButton(
                        onClick = { approvedIds = emptySet() },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(stringResource(R.string.forge_work_clear_all), style = MaterialTheme.typography.labelSmall)
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    findings.forEach { finding ->
                        val checked = finding.id in approvedIds
                        val distinctEvidenceUnits = remember(finding.evidence) {
                            finding.evidence
                                .mapNotNull { it.stepId ?: it.blockId.takeIf { b -> b.isNotBlank() } ?: "s${it.source}" }
                                .distinct()
                                .size
                        }
                        val repeated = distinctEvidenceUnits >= 2 || finding.details["repeated"] == "true"

                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = colors.surface,
                            border = BorderStroke(
                                width = if (checked) 0.9.dp else 0.5.dp,
                                color = if (checked) colors.primary.copy(alpha = 0.6f) else colors.outlineVariant.copy(alpha = 0.65f),
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(9.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.extraSmall)
                                        .clickable {
                                            approvedIds = if (checked) approvedIds - finding.id else approvedIds + finding.id
                                        },
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Checkbox(checked = checked, onCheckedChange = null)
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = finding.title,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.weight(1f),
                                            )
                                            CompactInlineTag(
                                                text = stringResource(
                                                    if (repeated) R.string.forge_work_temper_repeated
                                                    else R.string.forge_work_temper_single_obs,
                                                ),
                                                containerColor = if (repeated) colors.errorContainer else colors.secondaryContainer,
                                                contentColor = if (repeated) colors.onErrorContainer else colors.onSecondaryContainer,
                                            )
                                        }
                                        if (finding.reason.isNotBlank()) {
                                            Text(
                                                text = finding.reason,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = colors.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }

                                SelectionContainer {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        finding.evidence.forEach { ev ->
                                            if (ev.quote.isNotBlank()) {
                                                Text(
                                                    text = "“${ev.quote}”",
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                            }
                                            if (ev.finding.isNotBlank()) {
                                                Text(
                                                    text = ev.finding,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = colors.onSurfaceVariant,
                                                )
                                            }
                                        }
                                        if (finding.proposal.isNotBlank()) {
                                            Text(
                                                text = "${stringResource(R.string.forge_work_temper_approve_label)}: ${finding.proposal}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = colors.primary,
                                            )
                                        }
                                        ForgeItemDetailsBlock(
                                            item = finding,
                                            excludeKeys = setOf("repeated"),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Retest scope selection
            if (draft.tasks.isNotEmpty()) {
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
                Text(
                    text = stringResource(R.string.forge_work_temper_retest_scope),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.forge_work_temper_retest_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    draft.tasks.forEachIndexed { idx, task ->
                        val selected = task.id in retestTaskIds
                        CliChoiceChip(
                            label = task.title.ifBlank { "#${idx + 1}" },
                            selected = selected,
                            onClick = {
                                retestTaskIds = if (selected) retestTaskIds - task.id else retestTaskIds + task.id
                            },
                        )
                    }
                }
            }

            val approveCount = approvedIds.size
            val retestCount = retestTaskIds.size
            val canExecute = approveCount > 0 || retestCount > 0
            val executeLabel = when {
                approveCount > 0 && retestCount > 0 ->
                    stringResource(R.string.forge_work_temper_execute_both, approveCount, retestCount)

                approveCount > 0 ->
                    stringResource(R.string.forge_work_temper_execute_revise, approveCount)

                else ->
                    stringResource(R.string.forge_work_temper_execute_retest, retestCount)
            }
            val estReqs = (if (approveCount > 0) 1 else 0) + retestCount
            val targetStepId = if (approvedIds.isNotEmpty()) activeDiagnose.id else null
            ForgeActionBar(
                primaryLabel = executeLabel,
                primaryEnabled = canExecute,
                busy = busy,
                estimateText = if (canExecute) stringResource(R.string.forge_work_request_estimate, estReqs) else null,
                onPreview = {
                    onCommand(
                        "preview",
                        forgeCmd(
                            action = "revise_and_retest",
                            stepId = targetStepId,
                            itemIds = approvedIds.toList(),
                            taskIds = retestTaskIds.toList(),
                        ),
                    )
                },
                onPrimary = {
                    onCommand(
                        "runs",
                        forgeCmd(
                            action = "revise_and_retest",
                            stepId = targetStepId,
                            itemIds = approvedIds.toList(),
                            taskIds = retestTaskIds.toList(),
                        ),
                    )
                },
            )
        }
    }

    // 4. Stage 3: Per-task Before / After Retest Comparison (unretested tasks honestly badged)
    if (writeSteps.isNotEmpty() && draft.tasks.isNotEmpty()) {
        val anchorSeq = retestAnchorStep?.seq ?: activeDiagnose?.seq ?: Long.MAX_VALUE
        val hasPostWrites = writeSteps.any { it.seq > anchorSeq }
        ForgeCollapsibleSection(
            title = stringResource(R.string.forge_work_temper_retest_tab),
            summary = "${writeSteps.count { it.status == "done" }} / ${draft.tasks.size}",
            defaultExpanded = hasPostWrites || activeDiagnose == null,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                draft.tasks.forEachIndexed { idx, task ->
                    val taskWrites = writeSteps.filter { it.taskId == task.id }
                    val beforeStep = taskWrites.lastOrNull { it.seq <= anchorSeq }
                    val afterStep = taskWrites.lastOrNull { it.seq > anchorSeq }
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = colors.surface,
                        border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.6f)),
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
                                    text = task.title.ifBlank { "#${idx + 1}" },
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                if (retestAnchorStep != null && afterStep == null) {
                                    CompactInlineTag(
                                        text = stringResource(R.string.forge_work_temper_not_retested),
                                        containerColor = colors.surfaceContainerHighest,
                                        contentColor = colors.onSurfaceVariant,
                                    )
                                }
                            }
                            if (beforeStep != null) {
                                ForgeTrialPieceBlock(
                                    label = stringResource(R.string.forge_work_temper_before_label),
                                    step = beforeStep,
                                    stale = false,
                                )
                            }
                            if (afterStep != null) {
                                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
                                ForgeTrialPieceBlock(
                                    label = stringResource(R.string.forge_work_temper_after_label),
                                    step = afterStep,
                                    stale = false,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // 5. Revised Candidate Result, Editor & Save
    ForgeResultSection(
        method = "temper",
        draft = draft,
        onChange = onChange,
        steps = steps,
        busy = busy,
        onCommand = onCommand,
        onTrial = onTrial,
        trialTabLabelRes = R.string.forge_work_temper_retest_tab,
    )
}

package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.ForgeCommand
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgeItem
import me.rerere.rikkihub.data.distill.ForgeRevision
import me.rerere.rikkihub.data.distill.ForgeStep
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.SwitchSize

// ---- Visible Unicode code-point counting ----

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

private fun defaultAdoptedGroupIds(items: List<ForgeItem>): Set<String> =
    items.filter { item ->
        val preserve = item.details["preserve"]?.lowercase()
        val defaultChoice = item.details["default"]?.lowercase()
        preserve != "true" && defaultChoice != "keep"
    }.map { it.id }.toSet()

private fun updateReviseSelection(
    step: ForgeStep,
    allItems: List<ForgeItem>,
    nextSelected: Set<String>,
    nextOriginalFormat: Boolean,
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    ui: ForgeWorkUi,
) {
    if (draft.resultId != step.id) {
        onChange(draft.copy(resultId = step.id))
    }
    ui.updateWork(step.id) { cur ->
        val baseUpdated = cur.copy(
            selectedIds = nextSelected,
            originalFormat = nextOriginalFormat,
            savedStyleId = null,
            savedDigest = null,
        )
        val original = step.original
        if (baseUpdated.editsByBlock.isNotEmpty() && original != null) {
            val nextBase = runCatching {
                ForgeRevision.apply(original, allItems, nextSelected, nextOriginalFormat)
            }.getOrNull()
            if (nextBase != null) {
                reconcileEditsAgainstProjection(baseUpdated, nextBase)
            } else {
                baseUpdated
            }
        } else {
            baseUpdated
        }
    }
}

// ---- Condense (精炼) ----

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ForgeCondenseWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onTrial: (String) -> Unit,
    ui: ForgeWorkUi,
) {
    val colors = MaterialTheme.colorScheme
    val pickBg = forgePickTint()

    val latestRevAttempt = remember(steps) { steps.latestAttemptOfKinds(setOf("revise")) }
    val reviseSteps = remember(steps) {
        steps.filter {
            it.kind == "revise" &&
                it.status in setOf("done", "partial") &&
                it.output != null
        }
    }
    val activeRevStep = remember(reviseSteps, draft.resultId) {
        draft.resultId?.let { id -> reviseSteps.firstOrNull { it.id == id } }
            ?: reviseSteps.lastOrNull()
    }
    val activeResult = remember(steps, draft.resultId, ui.hydrationStates) {
        steps.resolveTerminalResult(draft, ui.hydrationStates)
    }
    var extraOpen by remember(activeResult != null) { mutableStateOf(activeResult == null) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ForgeSourcesSection(
            title = stringResource(R.string.forge_work_source_single_title),
            sources = draft.sources,
            styles = styles,
            allowMultiple = false,
            onSourcesChange = { onChange(draft.copy(sources = it)) },
            ui = ui,
        )

        if (activeResult != null) {
            ForgeSettingRow(
                title = stringResource(R.string.forge_edit_condense_extra_row),
                value = when {
                    draft.marks.isNotEmpty() -> stringResource(R.string.forge_work_marks_count, draft.marks.size)
                    draft.direction.isNotBlank() -> draft.direction.take(16)
                    else -> stringResource(R.string.forge_work_none)
                },
                showTopDivider = true,
                onClick = { extraOpen = !extraOpen },
            )
        }

        if (extraOpen) {
            ForgeMarksSection(
                title = stringResource(R.string.forge_edit_condense_locks_marks),
                source = draft.sources.firstOrNull(),
                marks = draft.marks,
                allowedKinds = listOf("delete", "keep", "lock"),
                onMarksChange = { onChange(draft.copy(marks = it)) },
            )
            ForgeFilledTextField(
                value = draft.direction,
                onValueChange = { onChange(draft.copy(direction = it)) },
                placeholder = stringResource(R.string.forge_work_condense_note_hint),
                minLines = 1,
                maxLines = 3,
            )
        }

        if (latestRevAttempt != null && latestRevAttempt.status in setOf("failed", "unconfirmed")) {
            ForgeStepErrorBox(step = latestRevAttempt)
        } else if (latestRevAttempt != null && latestRevAttempt.status in setOf("queued", "running")) {
            Text(
                text = stringResource(R.string.forge_edit_step_running_notice),
                fontSize = 13.sp,
                color = colors.onSurfaceVariant,
            )
        }

        // Instant selection checkboxes
        if (activeRevStep != null) {
            val allItems = activeRevStep.output?.items.orEmpty()
            val groupItems = remember(activeRevStep) { allItems.filter { it.kind == "group" } }
            val assessment = remember(activeRevStep) { activeRevStep.effectiveAssessment() }
            val stepWork = ui.workFor(activeRevStep.id)
            val defaults = remember(activeRevStep.id, groupItems) { defaultAdoptedGroupIds(groupItems) }
            val selectedIds = stepWork.selectedIds ?: defaults

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ForgeGroupHeader(
                    title = stringResource(R.string.forge_edit_condense_title),
                    subtitle = stringResource(R.string.forge_edit_condense_subtitle),
                )
                if (reviseSteps.size > 1) {
                    ForgeStepSelectorBar(
                        steps = reviseSteps,
                        selectedStepId = activeRevStep.id,
                        onSelect = { id ->
                            ui.updateWork(null) { it.copy(selectedStepId = null) }
                            onChange(draft.copy(resultId = id))
                        },
                        labelRes = R.string.forge_work_round_label,
                    )
                }
                ForgeStepWarningsNotice(step = activeRevStep)

                if (groupItems.isEmpty()) {
                    val emptyMsg = when {
                        assessment.canConcludeEmpty ->
                            stringResource(R.string.forge_edit_condense_no_cuts_done)
                        assessment.incomplete ->
                            stringResource(R.string.forge_edit_condense_incomplete)
                        else ->
                            stringResource(R.string.forge_edit_step_unverified_empty)
                    }
                    Text(
                        text = emptyMsg,
                        fontSize = 14.sp,
                        lineHeight = 21.sp,
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    Column {
                        groupItems.forEachIndexed { idx, item ->
                            val adopted = item.id in selectedIds
                            val isWholeGroup = item.patches.size > 1 ||
                                item.details["whole_block"] == "true" ||
                                item.details["granularity"] == "block" ||
                                item.details["mergedOverlap"] == "true"
                            ForgeCheckRow(
                                checked = adopted,
                                showTopDivider = idx > 0,
                                onToggle = {
                                    val nextIds = if (adopted) selectedIds - item.id else selectedIds + item.id
                                    updateReviseSelection(
                                        step = activeRevStep,
                                        allItems = allItems,
                                        nextSelected = nextIds,
                                        nextOriginalFormat = stepWork.originalFormat,
                                        draft = draft,
                                        onChange = onChange,
                                        ui = ui,
                                    )
                                },
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = item.title.ifBlank { item.reason.take(28) },
                                        fontSize = 15.sp,
                                        lineHeight = 21.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.onSurface,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (isWholeGroup) {
                                        Text(
                                            text = stringResource(R.string.forge_work_condense_whole_group),
                                            fontSize = 12.sp,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                }
                                if (item.reason.isNotBlank() && item.reason != item.title) {
                                    Text(
                                        text = item.reason,
                                        fontSize = 13.sp,
                                        lineHeight = 19.sp,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                                SelectionContainer {
                                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        item.patches.forEach { patch ->
                                            if (patch.before.isNotBlank() || patch.after.isNotBlank()) {
                                                val diffText = buildInlinePatchDiffAnnotated(
                                                    before = patch.before,
                                                    after = patch.after,
                                                    applied = adopted,
                                                    delColor = colors.onSurfaceVariant.copy(alpha = 0.8f),
                                                    insColor = colors.primary,
                                                    insBg = pickBg,
                                                    normalColor = colors.onSurface,
                                                )
                                                Text(
                                                    text = diffText,
                                                    fontSize = 14.sp,
                                                    lineHeight = 22.sp,
                                                )
                                            }
                                        }
                                    }
                                }
                                ForgeWhitelistedDetailsBlock(
                                    method = "condense",
                                    stepKind = activeRevStep.kind,
                                    item = item,
                                )
                            }
                        }
                    }

                    // Net character summary from authoritative projection + original layout switch
                    val baseline = activeRevStep.original
                    val currentStyle = ui.projection?.takeIf { activeResult?.id == activeRevStep.id }?.style
                        ?: activeRevStep.output?.style
                    if (baseline != null && currentStyle != null) {
                        val origChars = remember(baseline) { countVisibleStyleChars(baseline.blocks) }
                        val nextChars = remember(currentStyle) { countVisibleStyleChars(currentStyle.blocks) }
                        val delta = nextChars - origChars
                        val adoptedCount = groupItems.count { it.id in selectedIds }
                        val summaryText = when {
                            delta < 0 -> stringResource(
                                R.string.forge_edit_condense_summary_cut,
                                adoptedCount,
                                -delta,
                            )
                            delta > 0 -> stringResource(
                                R.string.forge_edit_condense_summary_add,
                                adoptedCount,
                                delta,
                            )
                            else -> stringResource(
                                R.string.forge_edit_condense_summary_same,
                                adoptedCount,
                            )
                        }
                        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = summaryText,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.onSurface,
                            )
                            if (selectedIds != defaults || stepWork.originalFormat) {
                                Text(
                                    text = stringResource(R.string.forge_work_condense_restore_defaults),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.primary,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .clickable {
                                            updateReviseSelection(
                                                step = activeRevStep,
                                                allItems = allItems,
                                                nextSelected = defaults,
                                                nextOriginalFormat = false,
                                                draft = draft,
                                                onChange = onChange,
                                                ui = ui,
                                            )
                                        }
                                        .padding(horizontal = 4.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 42.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.forge_work_condense_original_format),
                            fontSize = 14.sp,
                            color = colors.onSurface,
                        )
                        Switch(
                            checked = stepWork.originalFormat,
                            onCheckedChange = { checked ->
                                updateReviseSelection(
                                    step = activeRevStep,
                                    allItems = allItems,
                                    nextSelected = selectedIds,
                                    nextOriginalFormat = checked,
                                    draft = draft,
                                    onChange = onChange,
                                    ui = ui,
                                )
                            },
                            size = SwitchSize.Small,
                            contentDescription = stringResource(R.string.forge_work_condense_original_format),
                        )
                    }
                }
            }
        }

        ForgeResultSection(
            method = "condense",
            draft = draft,
            onChange = onChange,
            steps = steps,
            busy = busy,
            onCommand = onCommand,
            onTrial = onTrial,
            reportTabLabelRes = R.string.forge_edit_result_tab_changed,
            trialTabLabelRes = R.string.forge_edit_result_tab_trial,
            ui = ui,
        )
    }
}

// ---- Generalize (化炼) ----

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ForgeGeneralizeWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onTrial: (String) -> Unit,
    ui: ForgeWorkUi,
) {
    val colors = MaterialTheme.colorScheme
    val pickBg = forgePickTint()

    val latestRevAttempt = remember(steps) { steps.latestAttemptOfKinds(setOf("revise")) }
    val reviseSteps = remember(steps) {
        steps.filter {
            it.kind == "revise" &&
                it.status in setOf("done", "partial") &&
                it.output != null
        }
    }
    val activeRevStep = remember(reviseSteps, draft.resultId) {
        draft.resultId?.let { id -> reviseSteps.firstOrNull { it.id == id } }
            ?: reviseSteps.lastOrNull()
    }
    val activeResult = remember(steps, draft.resultId, ui.hydrationStates) {
        steps.resolveTerminalResult(draft, ui.hydrationStates)
    }
    var extraOpen by remember(activeResult != null) { mutableStateOf(activeResult == null) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ForgeSourcesSection(
            title = stringResource(R.string.forge_work_source_single_title),
            sources = draft.sources,
            styles = styles,
            allowMultiple = false,
            onSourcesChange = { onChange(draft.copy(sources = it)) },
            ui = ui,
        )

        if (activeResult != null) {
            ForgeSettingRow(
                title = stringResource(R.string.forge_edit_generalize_extra_row),
                value = when {
                    draft.marks.isNotEmpty() -> stringResource(R.string.forge_edit_feedback_locks_count, draft.marks.size)
                    draft.direction.isNotBlank() -> draft.direction.take(16)
                    else -> stringResource(R.string.forge_work_none)
                },
                showTopDivider = true,
                onClick = { extraOpen = !extraOpen },
            )
        }

        if (extraOpen) {
            ForgeMarksSection(
                title = stringResource(R.string.forge_edit_feedback_locks_row),
                source = draft.sources.firstOrNull(),
                marks = draft.marks,
                allowedKinds = listOf("lock"),
                onMarksChange = { onChange(draft.copy(marks = it)) },
            )
            ForgeFilledTextField(
                value = draft.direction,
                onValueChange = { onChange(draft.copy(direction = it)) },
                placeholder = stringResource(R.string.forge_work_generalize_note_hint),
                minLines = 1,
                maxLines = 3,
            )
        }

        if (latestRevAttempt != null && latestRevAttempt.status in setOf("failed", "unconfirmed")) {
            ForgeStepErrorBox(step = latestRevAttempt)
        } else if (latestRevAttempt != null && latestRevAttempt.status in setOf("queued", "running")) {
            Text(
                text = stringResource(R.string.forge_edit_step_running_notice),
                fontSize = 13.sp,
                color = colors.onSurfaceVariant,
            )
        }

        if (activeRevStep != null) {
            val allItems = activeRevStep.output?.items.orEmpty()
            val depItems = remember(activeRevStep) { allItems.filter { it.kind == "dependency" } }
            val assessment = remember(activeRevStep) { activeRevStep.effectiveAssessment() }
            val stepWork = ui.workFor(activeRevStep.id)
            val defaults = remember(activeRevStep.id, depItems) { defaultAdoptedGroupIds(depItems) }
            val selectedIds = stepWork.selectedIds ?: defaults

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ForgeGroupHeader(
                    title = stringResource(R.string.forge_edit_generalize_title),
                    subtitle = stringResource(R.string.forge_edit_generalize_subtitle),
                )
                if (reviseSteps.size > 1) {
                    ForgeStepSelectorBar(
                        steps = reviseSteps,
                        selectedStepId = activeRevStep.id,
                        onSelect = { id ->
                            ui.updateWork(null) { it.copy(selectedStepId = null) }
                            onChange(draft.copy(resultId = id))
                        },
                        labelRes = R.string.forge_work_round_label,
                    )
                }
                ForgeStepWarningsNotice(step = activeRevStep)

                if (depItems.isEmpty()) {
                    // only claim zero dependencies when step completed cleanly and canConcludeEmpty is true.
                    val emptyMsg = when {
                        assessment.canConcludeEmpty ->
                            stringResource(R.string.forge_edit_generalize_no_deps_done)
                        assessment.incomplete ->
                            stringResource(R.string.forge_edit_generalize_incomplete)
                        else ->
                            stringResource(R.string.forge_edit_step_unverified_empty)
                    }
                    Text(
                        text = emptyMsg,
                        fontSize = 14.sp,
                        lineHeight = 21.sp,
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    Column {
                        depItems.forEachIndexed { idx, item ->
                            val abstracted = item.id in selectedIds
                            ForgeCheckRow(
                                checked = abstracted,
                                showTopDivider = idx > 0,
                                onToggle = {
                                    val nextIds = if (abstracted) selectedIds - item.id else selectedIds + item.id
                                    updateReviseSelection(
                                        step = activeRevStep,
                                        allItems = allItems,
                                        nextSelected = nextIds,
                                        nextOriginalFormat = stepWork.originalFormat,
                                        draft = draft,
                                        onChange = onChange,
                                        ui = ui,
                                    )
                                },
                            ) {
                                Text(
                                    text = item.title.ifBlank { stringResource(R.string.forge_edit_unnamed_block) },
                                    fontSize = 15.sp,
                                    lineHeight = 21.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface,
                                )
                                SelectionContainer {
                                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        if (item.patches.isNotEmpty()) {
                                            item.patches.forEach { patch ->
                                                val diffText = buildInlinePatchDiffAnnotated(
                                                    before = patch.before,
                                                    after = patch.after,
                                                    applied = abstracted,
                                                    delColor = colors.onSurfaceVariant.copy(alpha = 0.8f),
                                                    insColor = colors.primary,
                                                    insBg = pickBg,
                                                    normalColor = colors.onSurface,
                                                )
                                                Text(
                                                    text = diffText,
                                                    fontSize = 14.5.sp,
                                                    lineHeight = 23.sp,
                                                )
                                            }
                                        } else {
                                            val origQuote = item.evidence.firstOrNull()?.quote.orEmpty()
                                            val replacement = item.proposal
                                            if (origQuote.isNotBlank() || replacement.isNotBlank()) {
                                                val diffText = buildInlinePatchDiffAnnotated(
                                                    before = origQuote,
                                                    after = replacement,
                                                    applied = abstracted,
                                                    delColor = colors.onSurfaceVariant.copy(alpha = 0.8f),
                                                    insColor = colors.primary,
                                                    insBg = pickBg,
                                                    normalColor = colors.onSurface,
                                                )
                                                Text(
                                                    text = diffText,
                                                    fontSize = 14.5.sp,
                                                    lineHeight = 23.sp,
                                                )
                                            }
                                        }
                                        if (item.reason.isNotBlank()) {
                                            Text(
                                                text = item.reason,
                                                fontSize = 12.5.sp,
                                                lineHeight = 18.sp,
                                                color = colors.onSurfaceVariant,
                                            )
                                        }
                                        ForgeWhitelistedDetailsBlock(
                                            method = "generalize",
                                            stepKind = activeRevStep.kind,
                                            item = item,
                                        )
                                    }
                                }
                            }
                        }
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
            reportTabLabelRes = R.string.forge_edit_result_tab_changed,
            trialTabLabelRes = R.string.forge_work_generalize_trial_tab,
            ui = ui,
        )
    }
}

// ---- Branch (衍炼) ----

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun ForgeBranchWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    onTrial: (String) -> Unit,
    ui: ForgeWorkUi,
) {
    val colors = MaterialTheme.colorScheme
    val inputWork = ui.workFor(null)
    val activeResult = remember(steps, draft.resultId, ui.hydrationStates) {
        steps.resolveTerminalResult(draft, ui.hydrationStates)
    }
    val latestRevAttempt = remember(steps) { steps.latestAttemptOfKinds(setOf("revise")) }

    val quickDirs = listOf(
        stringResource(R.string.forge_work_branch_quick_1),
        stringResource(R.string.forge_work_branch_quick_2),
        stringResource(R.string.forge_work_branch_quick_3),
    )

    // legacy draft with empty direction shows intent until user explicitly clears it.
    val directionCleared = inputWork.pendingComment == BRANCH_DIRECTION_CLEARED_SENTINEL
    val shownDirection = remember(draft.direction, draft.intent, directionCleared) {
        when {
            draft.direction.isNotBlank() -> draft.direction
            !directionCleared && draft.intent.isNotBlank() -> draft.intent
            else -> ""
        }
    }
    var directionField by remember { mutableStateOf(TextFieldValue(shownDirection, TextRange(shownDirection.length))) }
    LaunchedEffect(shownDirection) {
        if (directionField.text != shownDirection) {
            directionField = TextFieldValue(shownDirection, TextRange(shownDirection.length))
        }
    }
    var undoInsertText by remember { mutableStateOf<String?>(null) }
    var inputExpanded by remember(activeResult != null) { mutableStateOf(activeResult == null) }
    var locksOpen by remember { mutableStateOf(false) }

    val directionBringIntoView = remember { BringIntoViewRequester() }
    val directionFocusRequester = remember { FocusRequester() }

    LaunchedEffect(ui.missingTarget) {
        val target = ui.missingTarget ?: return@LaunchedEffect
        when (target.sectionId) {
            "sources" -> {
                // Expand input so mounted ForgeSourcesSection(ui = ui) scrolls, opens picker, and consumes target.
                inputExpanded = true
            }
            "direction" -> {
                inputExpanded = true
                directionBringIntoView.bringIntoView()
                runCatching { directionFocusRequester.requestFocus() }
                ui.consumeTarget()
            }
        }
    }

    fun applyDirectionEdit(nextText: String, nextSelection: TextRange) {
        directionField = TextFieldValue(nextText, nextSelection)
        if (nextText.isBlank()) {
            ui.updateWork(null) { it.copy(pendingComment = BRANCH_DIRECTION_CLEARED_SENTINEL) }
            onChange(
                draft.copy(
                    direction = "",
                    intent = if (draft.intent.isNotBlank()) "" else draft.intent,
                ),
            )
        } else {
            if (directionCleared) {
                ui.updateWork(null) { it.copy(pendingComment = "") }
            }
            onChange(draft.copy(direction = nextText))
        }
    }

    val lockMarks = remember(draft.marks) { draft.marks.filter { it.kind == "lock" } }

    val inputSection: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ForgeSourcesSection(
                title = stringResource(R.string.forge_work_source_mother_title),
                sources = draft.sources.take(1),
                styles = styles,
                allowMultiple = false,
                onSourcesChange = { next ->
                    val tail = if (draft.sources.size > 1) draft.sources.drop(1) else emptyList()
                    onChange(draft.copy(sources = next + tail))
                },
                ui = ui,
            )

            // Legacy multi-source records: show unused entries and allow switching any one to mother.
            if (draft.sources.size > 1) {
                val unused = draft.sources.drop(1)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.forge_edit_branch_other_sources, unused.size),
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        unused.forEachIndexed { offsetIdx, src ->
                            val realIdx = offsetIdx + 1
                            ForgeCleanChip(
                                label = "${forgeSourceDisplayName(src, styles)} · ${stringResource(R.string.forge_edit_branch_use_as_mother)}",
                                selected = false,
                                onClick = {
                                    val reordered = buildList {
                                        add(src)
                                        draft.sources.forEachIndexed { i, item ->
                                            if (i != realIdx) add(item)
                                        }
                                    }
                                    onChange(draft.copy(sources = reordered))
                                },
                            )
                        }
                    }
                }
            }

            // Locks folded into mother style detail row so only two text inputs stay visible.
            if (draft.sources.isNotEmpty() || lockMarks.isNotEmpty()) {
                ForgeSettingRow(
                    title = stringResource(R.string.forge_edit_feedback_locks_row),
                    value = if (lockMarks.isNotEmpty()) {
                        stringResource(R.string.forge_edit_feedback_locks_count, lockMarks.size)
                    } else {
                        stringResource(R.string.forge_edit_branch_mother_sub)
                    },
                    showTopDivider = true,
                    onClick = { locksOpen = !locksOpen },
                )
                if (locksOpen) {
                    ForgeMarksSection(
                        title = stringResource(R.string.forge_edit_feedback_locks_row),
                        source = draft.sources.firstOrNull(),
                        marks = lockMarks,
                        allowedKinds = listOf("lock"),
                        onMarksChange = { nextLocks ->
                            val nonLocks = draft.marks.filterNot { it.kind == "lock" }
                            onChange(draft.copy(marks = nonLocks + nextLocks))
                        },
                    )
                }
            }

            // Input 1: What to keep
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ForgeGroupHeader(title = stringResource(R.string.forge_edit_branch_keep_title))
                ForgeFilledTextField(
                    value = draft.keep,
                    onValueChange = { onChange(draft.copy(keep = it)) },
                    placeholder = stringResource(R.string.forge_work_branch_keep_hint),
                    minLines = 2,
                    maxLines = 4,
                )
            }

            // Input 2: Branch direction with cursor-aware chip insertion + undo
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ForgeGroupHeader(title = stringResource(R.string.forge_edit_branch_direction_title))
                ForgeFilledValueField(
                    value = directionField,
                    onValueChange = { incoming ->
                        undoInsertText = null
                        applyDirectionEdit(incoming.text, incoming.selection)
                    },
                    placeholder = stringResource(R.string.forge_work_branch_direction_hint),
                    minLines = 2,
                    maxLines = 4,
                    focusRequester = directionFocusRequester,
                    bringIntoViewRequester = directionBringIntoView,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    quickDirs.forEach { preset ->
                        val active = directionField.text.contains(preset)
                        ForgeCleanChip(
                            label = preset,
                            selected = active,
                            onClick = {
                                val current = directionField.text
                                undoInsertText = current
                                if (current.trim() == preset) {
                                    applyDirectionEdit("", TextRange.Zero)
                                } else if (active) {
                                    val removed = current
                                        .replace("，$preset", "")
                                        .replace("$preset，", "")
                                        .replace(", $preset", "")
                                        .replace("$preset, ", "")
                                        .replace(preset, "")
                                        .trim()
                                    applyDirectionEdit(removed, TextRange(removed.length))
                                } else if (current.isBlank()) {
                                    applyDirectionEdit(preset, TextRange(preset.length))
                                } else {
                                    val selStart = directionField.selection.min.coerceIn(0, current.length)
                                    val selEnd = directionField.selection.max.coerceIn(selStart, current.length)
                                    val before = current.substring(0, selStart)
                                    val after = current.substring(selEnd)
                                    val needLeadSep = before.isNotEmpty() && !before.last().isWhitespace() &&
                                        before.last() !in "，,、。；;：:"
                                    val needTrailSep = after.isNotEmpty() && !after.first().isWhitespace() &&
                                        after.first() !in "，,、。；;：:"
                                    val insertion = buildString {
                                        if (needLeadSep) append("，")
                                        append(preset)
                                        if (needTrailSep) append("，")
                                    }
                                    val nextText = before + insertion + after
                                    val nextCursor = before.length + insertion.length
                                    applyDirectionEdit(nextText, TextRange(nextCursor))
                                }
                            },
                        )
                    }
                    undoInsertText?.let { previous ->
                        ForgeCleanChip(
                            label = stringResource(R.string.forge_edit_branch_insert_undo),
                            selected = false,
                            onClick = {
                                undoInsertText = null
                                applyDirectionEdit(previous, TextRange(previous.length))
                            },
                        )
                    }
                }
            }

            if (latestRevAttempt != null && latestRevAttempt.status in setOf("failed", "unconfirmed")) {
                ForgeStepErrorBox(step = latestRevAttempt)
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (activeResult != null) {
            val motherName = draft.sources.firstOrNull()?.let { forgeSourceDisplayName(it, styles) }
                ?: stringResource(R.string.forge_edit_result_input_summary)
            val summary = if (shownDirection.isNotBlank()) {
                "$motherName · $shownDirection"
            } else {
                motherName
            }
            ForgeInputSummaryRow(
                text = summary,
                expanded = inputExpanded,
                onToggle = { inputExpanded = !inputExpanded },
            )
            if (inputExpanded) {
                inputSection()
            }
            ForgeResultSection(
                method = "branch",
                draft = draft,
                onChange = onChange,
                steps = steps,
                busy = busy,
                onCommand = onCommand,
                onTrial = onTrial,
                reportTabLabelRes = R.string.forge_edit_result_tab_changed,
                trialTabLabelRes = R.string.forge_edit_result_tab_trial,
                saveButtonLabelRes = R.string.forge_work_branch_save,
                ui = ui,
            )
        } else {
            inputSection()
        }
    }
}

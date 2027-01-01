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

internal enum class HydrationState {
    UNLOADED,
    LOADING,
    LOADED,
    FAILED,
}

internal data class ForgeHydrationGateStatus(
    val requiredIds: Set<String> = emptySet(),
    val unloadedIds: Set<String> = emptySet(),
    val loadingIds: Set<String> = emptySet(),
    val failedIds: Set<String> = emptySet(),
) {
    val isBlocked: Boolean
        get() = unloadedIds.isNotEmpty() || loadingIds.isNotEmpty() || failedIds.isNotEmpty()

    val hasFailure: Boolean
        get() = failedIds.isNotEmpty()

    val isLoading: Boolean
        get() = unloadedIds.isNotEmpty() || loadingIds.isNotEmpty()
}

private val RESULT_CANDIDATE_KINDS = setOf("compose", "revise", "revise_and_retest", "apply", "edit")

internal fun Map<String, HydrationState>.isStepIncomplete(step: ForgeStep): Boolean {
    if (step.isActiveStatus()) return false
    val state = this[step.id] ?: return false
    return state != HydrationState.LOADED
}

/**
 * Computes the complete required step dependency closure for the given Forge method using
 * summary-level metadata only (`kind`, `status`, `runId`, `unitKey`, `attempt`, `seq`,
 * `parentId`, `proseStepIds`).
 */
internal fun computeRequiredForgeStepIds(
    method: String,
    draft: ForgeDraft,
    steps: List<ForgeStep>,
    record: ForgeRecordCopy? = null,
    selectedStepId: String? = null,
): Set<String> {
    if (steps.isEmpty()) return emptySet()
    val byId = steps.associateBy { it.id }
    val roots = LinkedHashSet<String>()

    fun addIfPresent(id: String?) {
        if (!id.isNullOrBlank() && id in byId) roots.add(id)
    }

    fun latestUnitAttempts(kinds: Set<String>): List<ForgeStep> =
        steps.asSequence()
            .filter { it.kind in kinds }
            .groupBy { it.runId to it.unitKey }
            .values
            .map { attempts -> attempts.maxBy { it.attempt } }
            .sortedBy { it.seq }

    // 1. Explicit selection, draft pointers, work-copy references, and choice/source links.
    addIfPresent(draft.resultId)
    addIfPresent(draft.analysisId)
    addIfPresent(selectedStepId)
    addIfPresent(record?.activeStepId)
    record?.byStep?.forEach { (stepId, work) ->
        if (stepId.isNotBlank() && work.hasMeaningfulData()) addIfPresent(stepId)
        addIfPresent(work.selectedStepId)
    }
    draft.choices.forEach { addIfPresent(it.stepId) }
    draft.sources.forEach { addIfPresent(it.stepId) }

    // 2. Latest terminal result candidate so resolveActiveResult never falls back to an older loaded step.
    steps.lastOrNull {
        it.kind in RESULT_CANDIDATE_KINDS && it.status in setOf("done", "partial")
    }?.let { roots.add(it.id) }

    // 3. Per-method required review / synthesis closure.
    when (method) {
        "extract" -> {
            latestUnitAttempts(setOf("find_evidence"))
                .filter { !it.isActiveStatus() }
                .forEach { roots.add(it.id) }
            latestUnitAttempts(setOf("write", "write_original", "rewrite"))
                .lastOrNull { !it.isActiveStatus() }
                ?.let { roots.add(it.id) }
        }

        "heart" -> {
            steps.filter { it.kind == "explore" && !it.isActiveStatus() }
                .forEach { roots.add(it.id) }
            latestUnitAttempts(setOf("compose")).lastOrNull { !it.isActiveStatus() }?.let { roots.add(it.id) }
            latestUnitAttempts(setOf("write", "write_original", "rewrite"))
                .lastOrNull { !it.isActiveStatus() }
                ?.let { roots.add(it.id) }
        }

        "feedback" -> {
            latestUnitAttempts(setOf("write", "write_original", "rewrite"))
                .filter { !it.isActiveStatus() }
                .forEach { roots.add(it.id) }
            latestUnitAttempts(setOf("derive_task")).lastOrNull { !it.isActiveStatus() }?.let { roots.add(it.id) }
            latestUnitAttempts(setOf("revise", "apply", "edit"))
                .lastOrNull { !it.isActiveStatus() }
                ?.let { roots.add(it.id) }
        }

        "condense", "generalize" -> {
            latestUnitAttempts(setOf("revise")).lastOrNull { !it.isActiveStatus() }?.let { roots.add(it.id) }
            latestUnitAttempts(setOf("apply", "edit")).lastOrNull { !it.isActiveStatus() }?.let { roots.add(it.id) }
        }

        "branch" -> {
            latestUnitAttempts(setOf("revise")).lastOrNull { !it.isActiveStatus() }?.let { roots.add(it.id) }
            latestUnitAttempts(setOf("apply", "edit")).lastOrNull { !it.isActiveStatus() }?.let { roots.add(it.id) }
            latestUnitAttempts(setOf("write", "write_original", "rewrite"))
                .lastOrNull { !it.isActiveStatus() }
                ?.let { roots.add(it.id) }
        }

        "blend" -> {
            val analyses = latestUnitAttempts(setOf("analyze_blend"))
            val activeAnalysis = draft.analysisId?.let { id -> analyses.lastOrNull { it.id == id } }
                ?: analyses.lastOrNull { it.status in setOf("done", "partial") }
                ?: analyses.lastOrNull()
            activeAnalysis?.let { roots.add(it.id) }
            val proseAttempts = latestUnitAttempts(setOf("extract_prose"))
            val latestProse = proseAttempts.lastOrNull()
            val runId = activeAnalysis?.runId ?: latestProse?.runId
            val currentRunProse = proseAttempts.filter { it.runId == runId }
            val referenced = (activeAnalysis?.proseStepIds.orEmpty().ifEmpty { currentRunProse.flatMap { it.proseStepIds } }).toSet()
            proseAttempts.filter { (it.runId == runId || it.id in referenced) && !it.isActiveStatus() }
                .forEach { roots.add(it.id) }
            latestUnitAttempts(setOf("compose")).lastOrNull { !it.isActiveStatus() }?.let { roots.add(it.id) }
        }

        "compare" -> {
            val compares = latestUnitAttempts(setOf("compare"))
            val activeCompare = draft.analysisId?.let { id -> compares.lastOrNull { it.id == id } }
                ?: compares.lastOrNull { it.status in setOf("done", "partial") }
                ?: compares.lastOrNull()
            activeCompare?.let { roots.add(it.id) }
            latestUnitAttempts(setOf("write", "rewrite"))
                .filter { !it.isActiveStatus() }
                .forEach { roots.add(it.id) }
        }

        "temper" -> {
            latestUnitAttempts(setOf("generate_tasks"))
                .lastOrNull { !it.isActiveStatus() }
                ?.let { roots.add(it.id) }
            latestUnitAttempts(setOf("write", "rewrite"))
                .filter { !it.isActiveStatus() }
                .forEach { roots.add(it.id) }
            val diagnoses = latestUnitAttempts(setOf("diagnose"))
            val activeDiag = draft.analysisId?.let { id -> diagnoses.lastOrNull { it.id == id } }
                ?: diagnoses.lastOrNull { it.status in setOf("done", "partial") }
                ?: diagnoses.lastOrNull()
            activeDiag?.let { roots.add(it.id) }
            latestUnitAttempts(setOf("revise_and_retest"))
                .lastOrNull { it.status in setOf("done", "partial") }
                ?.let { roots.add(it.id) }
        }
    }

    // 4. Transitive closure over parentId & proseStepIds.
    val closure = LinkedHashSet<String>()
    val queue = ArrayDeque<String>(roots)
    while (queue.isNotEmpty()) {
        val id = queue.removeFirst()
        val step = byId[id] ?: continue
        if (step.isActiveStatus()) continue
        if (!closure.add(id)) continue
        step.parentId?.takeIf { it.isNotBlank() && it in byId && it !in closure }?.let(queue::addLast)
        step.proseStepIds.forEach { pid ->
            if (pid.isNotBlank() && pid in byId && pid !in closure) queue.addLast(pid)
        }
    }
    return closure
}

/**
 * Evaluates whether any step required by the current method's dependency closure or latest
 * result/analysis is still UNLOADED, LOADING, or FAILED (R-Beta S-2 hard gate).
 */
internal fun evaluateForgeHydrationGate(
    method: String,
    draft: ForgeDraft,
    steps: List<ForgeStep>,
    hydrationStates: Map<String, HydrationState>,
    record: ForgeRecordCopy? = null,
    selectedStepId: String? = null,
): ForgeHydrationGateStatus {
    val required = computeRequiredForgeStepIds(method, draft, steps, record, selectedStepId)
    if (required.isEmpty()) return ForgeHydrationGateStatus()
    val unloaded = LinkedHashSet<String>()
    val loading = LinkedHashSet<String>()
    val failed = LinkedHashSet<String>()
    for (id in required) {
        when (hydrationStates[id] ?: HydrationState.UNLOADED) {
            HydrationState.LOADED -> Unit
            HydrationState.LOADING -> loading.add(id)
            HydrationState.FAILED -> failed.add(id)
            HydrationState.UNLOADED -> unloaded.add(id)
        }
    }
    return ForgeHydrationGateStatus(
        requiredIds = required,
        unloadedIds = unloaded,
        loadingIds = loading,
        failedIds = failed,
    )
}

internal fun List<ForgeStep>.resultStyleSteps(): List<ForgeStep> =
    filter { step ->
        step.status in setOf("done", "partial") &&
            step.output?.style != null &&
            step.effectiveAssessment().canSave
    }

internal fun List<ForgeStep>.resolveActiveResult(
    draft: ForgeDraft,
    hydrationStates: Map<String, HydrationState> = emptyMap(),
): ForgeStep? {
    // S-2 hard gate: if the explicitly selected result is not yet LOADED, never fall back to an earlier step.
    val explicitId = draft.resultId
    if (explicitId != null) {
        val explicitStep = lastOrNull { it.id == explicitId }
        if (explicitStep != null && hydrationStates.isStepIncomplete(explicitStep)) {
            return null
        }
    }
    val results = resultStyleSteps()
    val selected = explicitId?.let { id -> results.lastOrNull { it.id == id } }
    if (selected != null) return selected

    // S-2 hard gate: if a newer terminal result-producing step is UNLOADED/LOADING/FAILED,
    // never silently fall back to an earlier loaded result.
    val latestLoaded = results.lastOrNull()
    val latestLoadedSeq = latestLoaded?.seq ?: -1L
    val hasNewerIncompleteResult = any { step ->
        step.kind in RESULT_CANDIDATE_KINDS &&
            step.status in setOf("done", "partial") &&
            step.seq > latestLoadedSeq &&
            hydrationStates.isStepIncomplete(step)
    }
    if (hasNewerIncompleteResult) return null
    return latestLoaded
}

internal fun List<ForgeStep>.resolveActiveAnalysis(
    draft: ForgeDraft,
    kinds: Set<String>,
    hydrationStates: Map<String, HydrationState> = emptyMap(),
): ForgeStep? {
    // S-2 hard gate: never fall back to an earlier analysis when selected or newer analysis is not LOADED.
    val explicitId = draft.analysisId
    if (explicitId != null) {
        val explicitStep = lastOrNull { it.id == explicitId && it.kind in kinds }
        if (explicitStep != null && hydrationStates.isStepIncomplete(explicitStep)) {
            return null
        }
    }
    val matching = filter { step ->
        step.kind in kinds &&
            step.status in setOf("done", "partial") &&
            step.output != null &&
            step.effectiveAssessment().canUseAnalysis
    }
    val selected = explicitId?.let { id -> matching.lastOrNull { it.id == id } }
    if (selected != null) return selected

    val latestLoaded = matching.lastOrNull()
    val latestLoadedSeq = latestLoaded?.seq ?: -1L
    val hasNewerIncompleteAnalysis = any { step ->
        step.kind in kinds &&
            step.status in setOf("done", "partial") &&
            step.seq > latestLoadedSeq &&
            hydrationStates.isStepIncomplete(step)
    }
    if (hasNewerIncompleteAnalysis) return null
    return latestLoaded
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

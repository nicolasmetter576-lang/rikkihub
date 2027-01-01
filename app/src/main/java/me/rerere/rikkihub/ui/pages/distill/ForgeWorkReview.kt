package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.DistillTrialTask
import me.rerere.rikkihub.data.distill.ForgeChoice
import me.rerere.rikkihub.data.distill.ForgeCommand
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgeEvidence
import me.rerere.rikkihub.data.distill.ForgeFreshness
import me.rerere.rikkihub.data.distill.ForgeItem
import me.rerere.rikkihub.data.distill.ForgePresentation
import me.rerere.rikkihub.data.distill.ForgeSource
import me.rerere.rikkihub.data.distill.ForgeSpan
import me.rerere.rikkihub.data.distill.ForgeStep
import me.rerere.rikkihub.data.distill.ForgeStyle
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.LocalDesign

// ---- Shared private helpers for Blend / Compare / Temper ----

private val ENUM_DETAIL_KEYS = setOf(
    "cause",
    "status",
    "violation",
    "escalated",
    "locked",
    "hasLockedTarget",
)

private fun List<ForgeStep>.latestUnitAttempts(kinds: Set<String>): List<ForgeStep> =
    filter { it.kind in kinds }
        .groupBy { it.runId to it.unitKey }
        .values
        .map { attempts -> attempts.maxBy { it.attempt } }
        .sortedBy { it.seq }

private fun List<ForgeStep>.usableAnalyses(kinds: Set<String>): List<ForgeStep> =
    latestUnitAttempts(kinds).filter { step ->
        step.status in setOf("done", "partial") &&
            step.output != null &&
            step.effectiveAssessment().canUseAnalysis
    }

private fun List<ForgeStep>.pickActiveAnalysis(
    draft: ForgeDraft,
    usable: List<ForgeStep>,
    kinds: Set<String>,
    hydrationStates: Map<String, HydrationState> = emptyMap(),
): ForgeStep? {
    val explicitId = draft.analysisId
    if (explicitId != null) {
        val explicitStep = lastOrNull { it.id == explicitId && it.kind in kinds }
        if (explicitStep != null && hydrationStates.isStepIncomplete(explicitStep)) {
            return null
        }
    }
    val selected = explicitId?.let { id -> usable.lastOrNull { it.id == id } }
    if (selected != null) return selected

    val latestLoaded = usable.lastOrNull()
    val latestLoadedSeq = latestLoaded?.seq ?: -1L
    val hasNewerIncomplete = latestUnitAttempts(kinds).any { step ->
        step.status in setOf("done", "partial") &&
            step.seq > latestLoadedSeq &&
            hydrationStates.isStepIncomplete(step)
    }
    if (hasNewerIncomplete) return null
    return latestLoaded
}

private fun ForgeStep.isFailedOrStoppedOrUnconfirmed(): Boolean =
    status in setOf("failed", "stopped", "unconfirmed")

private fun ForgeStep.isRunningOrQueued(): Boolean =
    status in setOf("queued", "running", "stopping")

@Composable
private fun ForgeReviewErrorBanner(
    step: ForgeStep,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val corner = LocalDesign.current.corner
    val effectiveCode = step.errorCode?.takeIf { it.isNotBlank() } ?: when (step.status) {
        "stopped" -> "stopped_by_user"
        "unconfirmed" -> "unconfirmed_result"
        else -> null
    }
    val pres = remember(effectiveCode, step.errorHttpStatus, step.canRetryNonStream) {
        ForgePresentation.errorPresentation(
            code = effectiveCode,
            httpStatus = step.errorHttpStatus,
            canRetryNonStream = step.canRetryNonStream,
        )
    }
    var expanded by remember(step.id, step.status, effectiveCode) { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(corner))
            .background(colors.surfaceContainerLow)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (step.status == "stopped") colors.onSurfaceVariant else colors.error),
            )
            Text(
                text = stringResource(pres.titleRes),
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = colors.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(if (expanded) R.string.forge_work_collapse else R.string.forge_work_error_what_to_do),
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = colors.primary,
            )
        }
        if (expanded) {
            Text(
                text = stringResource(pres.reasonRes),
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.5.sp, lineHeight = 21.sp),
                color = colors.onSurfaceVariant,
            )
            Text(
                text = stringResource(pres.actionRes),
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = colors.primary,
            )
        }
    }
}

@Composable
private fun ForgeReviewStepWarnings(
    step: ForgeStep,
    modifier: Modifier = Modifier,
) {
    if (step.status !in setOf("done", "partial")) return
    val rawWarnings = step.output?.warnings.orEmpty()
    if (rawWarnings.isEmpty()) return
    val resIds = remember(step.id, rawWarnings) {
        rawWarnings.map { ForgePresentation.warningRes(it) }.distinct()
    }
    var expanded by remember(step.id) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(4.dp))
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(vertical = 4.dp),
        ) {
            Text(
                text = stringResource(R.string.forge_work_warnings_title, resIds.size),
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = colors.onSurfaceVariant,
            )
        }
        if (expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                resIds.forEach { resId ->
                    Text(
                        text = "• ${stringResource(resId)}",
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun ForgeReviewFreshnessNotice(
    freshness: ForgeFreshness,
    primaryBlocks: List<DistillBlock>,
    tasks: List<DistillTrialTask>,
    modifier: Modifier = Modifier,
) {
    if (freshness.fresh) return
    val colors = MaterialTheme.colorScheme
    val unnamedBlock = stringResource(R.string.forge_work_unnamed_block)
    val baseReason = stringResource(freshness.reasonLabelRes())
    val detailTarget = when {
        !freshness.blockId.isNullOrBlank() -> primaryBlocks
            .firstOrNull { it.id == freshness.blockId }
            ?.let { forgeInputBlockTitle(it.title, it.key, unnamedBlock) }
        !freshness.taskId.isNullOrBlank() -> tasks
            .firstOrNull { it.id == freshness.taskId }
            ?.let { it.title.ifBlank { it.prompt.take(18) } }
        else -> null
    }
    val headline = if (!detailTarget.isNullOrBlank()) {
        stringResource(R.string.forge_work_stale_with_detail, baseReason, detailTarget)
    } else {
        baseReason
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(LocalDesign.current.corner))
            .background(colors.surfaceContainerLow)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = headline,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontSize = 13.5.sp,
                lineHeight = 20.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = colors.onSurface,
        )
        Text(
            text = stringResource(R.string.forge_work_stale_old_usable),
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
            color = colors.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeReviewRoundSelector(
    steps: List<ForgeStep>,
    selectedId: String,
    onSelect: (String) -> Unit,
) {
    if (steps.size <= 1) return
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        steps.forEachIndexed { idx, step ->
            ForgeInputChip(
                label = stringResource(R.string.forge_work_round_label, idx + 1),
                selected = step.id == selectedId,
                onClick = { onSelect(step.id) },
            )
        }
    }
}

@Composable
private fun ForgeReviewSummaryBar(
    text: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 40.dp)
                .clickable(role = Role.Button, onClick = onToggle)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(if (expanded) R.string.forge_work_collapse else R.string.forge_work_summary_edit),
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = colors.primary,
            )
        }
        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.8f))
    }
}

@Composable
private fun ForgeReviewWhitelistedDetails(
    method: String,
    stepKind: String,
    item: ForgeItem,
    excludeKeys: Set<String> = emptySet(),
    modifier: Modifier = Modifier,
) {
    val allowed = remember(method, stepKind, item.kind) {
        ForgePresentation.allowedKeys(method, stepKind, item.kind)
    }
    if (allowed.isEmpty() || item.details.isEmpty()) return

    val resolvedRows = buildList<Pair<Int, String>> {
        for ((key, rawValue) in item.details) {
            if (key !in allowed || key in excludeKeys) continue
            val value = rawValue.trim()
            if (value.isEmpty()) continue
            val keyRes = ForgePresentation.keyRes(key) ?: continue
            if (key in ENUM_DETAIL_KEYS) {
                val valRes = ForgePresentation.valueRes(key, value) ?: continue
                add(keyRes to stringResource(valRes))
            } else {
                add(keyRes to value)
            }
        }
    }
    if (resolvedRows.isEmpty()) return

    val colors = MaterialTheme.colorScheme
    SelectionContainer {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            resolvedRows.forEach { (labelRes, valueText) ->
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = stringResource(labelRes),
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = colors.primary,
                    )
                    Text(
                        text = valueText,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 14.sp,
                            lineHeight = 21.sp,
                        ),
                        color = colors.onSurface,
                    )
                }
            }
        }
    }
}

// ---- Blend ----

private data class BlendPrimarySwapBackup(
    val sources: List<ForgeSource>,
    val marks: List<ForgeSpan>,
    val choices: List<ForgeChoice>,
    val analysisId: String?,
)

@Composable
internal fun ForgeBlendWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    @Suppress("UNUSED_PARAMETER") onFreeBlend: () -> Unit,
    onTrial: (String) -> Unit,
    ui: ForgeWorkUi,
) {
    val colors = MaterialTheme.colorScheme
    val primarySource = draft.sources.firstOrNull()?.takeIf { it.kind == "style" }
    val primaryData = rememberForgeStyleData(primarySource, loadExtra = false)

    val analysisAttempts = remember(steps) { steps.latestUnitAttempts(setOf("analyze_blend")) }
    val latestAnalysisAttempt = analysisAttempts.lastOrNull()
    val usableAnalyses = remember(steps) { steps.usableAnalyses(setOf("analyze_blend")) }
    val activeAnalysis = remember(steps, draft.analysisId, usableAnalyses, ui.hydrationStates) {
        steps.pickActiveAnalysis(draft, usableAnalyses, setOf("analyze_blend"), ui.hydrationStates)
    }

    val proseSteps = remember(steps, activeAnalysis) {
        val attempts = steps.latestUnitAttempts(setOf("extract_prose"))
        val latest = attempts.lastOrNull()
        val extracting = latest != null && latest.seq > (latestAnalysisAttempt?.seq ?: -1L) &&
            activeAnalysis?.id == latestAnalysisAttempt?.id
        val analysis = if (extracting) null else activeAnalysis ?: latestAnalysisAttempt
        val runId = analysis?.runId ?: latest?.runId
        val current = attempts.filter { it.runId == runId }
        val ids = analysis?.proseStepIds.orEmpty().ifEmpty { current.flatMap { it.proseStepIds } }
        val referenced = ids.toSet()
        attempts.filter { it.runId == runId || it.id in referenced }
            .sortedWith(compareBy({ it.source }, { it.unitKey.substringAfter(":b", "").substringBefore(':').toIntOrNull() }))
    }

    val activeResult = remember(steps, draft.resultId, ui.hydrationStates) {
        steps.resolveTerminalResult(draft, ui.hydrationStates)
    }
    val resultIsNewest = steps.isResultStage(activeResult, activeAnalysis?.seq ?: -1L)

    var inputsExpanded by remember { mutableStateOf(false) }
    var noteExpanded by remember(draft.direction.isNotBlank()) { mutableStateOf(draft.direction.isNotBlank()) }
    var swapBackup by remember { mutableStateOf<BlendPrimarySwapBackup?>(null) }

    LaunchedEffect(ui.missingTarget) {
        val target = ui.missingTarget ?: return@LaunchedEffect
        if (target.sectionId == "sources" && resultIsNewest && !inputsExpanded) {
            inputsExpanded = true
        }
    }

    val sourcesSummary = draft.sources.map { forgeSourceDisplayName(it, styles) }.joinToString(" + ")
        .ifBlank { stringResource(R.string.forge_work_sources_title) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (resultIsNewest) {
            ForgeReviewSummaryBar(
                text = stringResource(R.string.forge_work_blend_summary, sourcesSummary),
                expanded = inputsExpanded,
                onToggle = { inputsExpanded = !inputsExpanded },
            )
        }

        if (!resultIsNewest || inputsExpanded) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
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
                    onSourcesChange = { nextSources ->
                        onChange(draft.copy(sources = nextSources))
                    },
                    ui = ui,
                    marks = draft.marks,
                    allowedMarkKinds = listOf("lock"),
                    onMarksChange = { nextMarks -> onChange(draft.copy(marks = nextMarks)) },
                    onPrimaryStyleSwapped = { _, _, reordered ->
                        val hadPrimarySpecificState = draft.marks.isNotEmpty() || draft.choices.isNotEmpty()
                        if (hadPrimarySpecificState) {
                            swapBackup = BlendPrimarySwapBackup(
                                sources = draft.sources,
                                marks = draft.marks,
                                choices = draft.choices,
                                analysisId = draft.analysisId,
                            )
                        }
                        onChange(
                            draft.copy(
                                sources = reordered,
                                marks = emptyList(),
                                choices = emptyList(),
                                analysisId = null,
                            ),
                        )
                    },
                )

                swapBackup?.let { backup ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp)
                            .clip(RoundedCornerShape(LocalDesign.current.corner))
                            .background(colors.surfaceContainerLow)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.forge_work_blend_primary_swapped),
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
                                onChange(
                                    draft.copy(
                                        sources = backup.sources,
                                        marks = backup.marks,
                                        choices = backup.choices,
                                        analysisId = backup.analysisId,
                                    ),
                                )
                                swapBackup = null
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.forge_work_blend_undo_swap),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }

                if (primarySource != null) {
                    ForgeMarksSection(
                        title = stringResource(R.string.forge_work_locks_title),
                        source = primarySource,
                        marks = draft.marks,
                        allowedKinds = listOf("lock"),
                        onMarksChange = { onChange(draft.copy(marks = it)) },
                    )
                }

                ForgeTemplatePickerRow(
                    selectedTemplateId = draft.templateId,
                    onSelect = { onChange(draft.copy(templateId = it)) },
                )

                // Collapsible optional blending note
                ForgeInputSettingRow(
                    title = stringResource(R.string.forge_work_note_row_label),
                    value = draft.direction.trim().ifBlank { stringResource(R.string.forge_work_note_none) },
                    expandedState = noteExpanded,
                    showTopDivider = true,
                    onClick = { noteExpanded = !noteExpanded },
                )
                if (noteExpanded) {
                    ForgeInputTextField(
                        value = draft.direction,
                        onValueChange = { onChange(draft.copy(direction = it)) },
                        placeholder = stringResource(R.string.forge_work_blend_note_hint),
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.padding(top = 6.dp, bottom = 4.dp),
                    )
                }
            }
        }

        // Result comes first right under the compact summary bar when newly produced.
        if (resultIsNewest) {
            ForgeResultSection(
                method = "blend",
                draft = draft,
                onChange = onChange,
                steps = steps,
                busy = busy,
                onCommand = onCommand,
                onTrial = onTrial,
                reportTabLabelRes = R.string.forge_work_blend_report_tab,
                ui = ui,
            )
        }

        if (proseSteps.isNotEmpty()) {
            ForgeBlendProseSummary(proseSteps, ui.inspectStep)
        }

        // Analysis attempt status & Conflict Review
        if (latestAnalysisAttempt != null) {
            when {
                latestAnalysisAttempt.isRunningOrQueued() -> {
                    Text(
                        text = stringResource(R.string.forge_work_analysis_running),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                        color = colors.onSurfaceVariant,
                    )
                }
                latestAnalysisAttempt.isFailedOrStoppedOrUnconfirmed() -> {
                    ForgeReviewErrorBanner(step = latestAnalysisAttempt)
                }
                activeAnalysis == null -> {
                    val assess = latestAnalysisAttempt.effectiveAssessment()
                    Text(
                        text = stringResource(
                            if (assess.incomplete) R.string.forge_work_analysis_incomplete
                            else R.string.forge_work_analysis_unverifiable,
                        ),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }

        if (activeAnalysis != null) {
            ui.freshness?.takeIf { !it.fresh }?.let { stale ->
                ForgeReviewFreshnessNotice(
                    freshness = stale,
                    primaryBlocks = primaryData.resolvedBlocks,
                    tasks = draft.tasks,
                )
            }

            val isShowingPreviousRound = latestAnalysisAttempt != null && latestAnalysisAttempt.id != activeAnalysis.id
            val roundIndex = (usableAnalyses.indexOfFirst { it.id == activeAnalysis.id } + 1).coerceAtLeast(1)

            ForgeBlendAnalysisSection(
                draft = draft,
                onChange = onChange,
                styles = styles,
                primaryBlocks = primaryData.resolvedBlocks,
                usableAnalyses = usableAnalyses,
                activeAnalysis = activeAnalysis,
                isShowingPreviousRound = isShowingPreviousRound,
                roundIndex = roundIndex,
                ui = ui,
            )
        }

        // Keep prior result accessible when re-analyzing a newer round
        if (!resultIsNewest && activeResult != null) {
            ForgeResultSection(
                method = "blend",
                draft = draft,
                onChange = onChange,
                steps = steps,
                busy = busy,
                onCommand = onCommand,
                onTrial = onTrial,
                reportTabLabelRes = R.string.forge_work_blend_report_tab,
                ui = ui,
            )
        }
    }
}

@Composable
private fun ForgeBlendProseSummary(steps: List<ForgeStep>, inspectStep: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val readable = steps.filter { it.status in setOf("done", "partial") && it.output != null }
    val count = readable.sumOf { it.output?.items.orEmpty().size }
    val running = steps.any { it.isRunningOrQueued() }
    val loading = steps.any { it.status in setOf("done", "partial") && it.output == null }
    val issue = steps.firstOrNull { it.status == "partial" || it.isFailedOrStoppedOrUnconfirmed() }
    val status = when {
        running -> stringResource(R.string.forge_work_status_running)
        loading -> stringResource(R.string.forge_work_loading)
        else -> null
    }
    var expanded by remember(steps.first().id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        if (count > 0) {
            ForgeInputSettingRow(
                title = stringResource(R.string.forge_work_blend_prose_extracted),
                value = stringResource(R.string.forge_work_blend_prose_count, count),
                badge = status,
                expandedState = expanded,
                onClick = { expanded = !expanded },
            )
            if (expanded) {
                val groups = readable.filterNot { it.output?.items.isNullOrEmpty() }.groupBy { it.source }
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        groups.forEach { (source, batches) ->
                            if (groups.size > 1) {
                                val first = batches.first().output?.items?.first()
                                Text(
                                    text = first?.details?.get("sourceTitle").orEmpty().ifBlank {
                                        source?.let { stringResource(R.string.forge_work_source_index, it) }
                                            ?: stringResource(R.string.forge_work_kind_prose)
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.primary,
                                )
                            }
                            batches.forEach { batch ->
                                batch.output?.items.orEmpty().forEach { item ->
                                    key(batch.id, item.id) { ForgeProseTechnique(item) }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (issue != null || count == 0 && !running && !loading) {
            val step = issue ?: steps.first()
            if (step.isFailedOrStoppedOrUnconfirmed()) {
                ForgeReviewErrorBanner(step = step)
            }
            ForgeInputSettingRow(
                title = stringResource(
                    if (count == 0) R.string.forge_work_blend_prose_empty else R.string.forge_work_status_partial,
                ),
                value = stringResource(R.string.forge_shell_step_view_detail),
                onClick = { inspectStep(step.id) },
            )
        }
    }
}

@Composable
private fun ForgeProseTechnique(item: ForgeItem) {
    val colors = MaterialTheme.colorScheme
    val category = item.details["targetTitle"].orEmpty().ifBlank {
        stringResource(R.string.forge_shell_unclassified_block)
    }
    val quotes = item.evidence.filter { it.start >= 0 && it.quote.isNotBlank() }
    var showAll by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (item.title.isNotBlank() && item.title != category && item.title != item.proposal) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            Text(category, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        Text(item.proposal, style = MaterialTheme.typography.bodyMedium)
        quotes.take(if (showAll) quotes.size else 1).forEach { evidence ->
            Text(
                text = "「${evidence.quote}」",
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Serif),
                color = colors.onSurfaceVariant,
            )
        }
        if (quotes.size > 1) {
            Text(
                text = if (showAll) stringResource(R.string.forge_work_collapse)
                else stringResource(R.string.forge_edit_feedback_show_more, quotes.size - 1),
                style = MaterialTheme.typography.labelMedium,
                color = colors.primary,
                modifier = Modifier.clickable(role = Role.Button) { showAll = !showAll }.padding(vertical = 6.dp),
            )
        }
        if (quotes.size < item.evidence.size) {
            Text(
                stringResource(R.string.forge_work_unverified),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ForgeBlendAnalysisSection(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    primaryBlocks: List<DistillBlock>,
    usableAnalyses: List<ForgeStep>,
    activeAnalysis: ForgeStep,
    isShowingPreviousRound: Boolean,
    roundIndex: Int,
    ui: ForgeWorkUi,
) {
    val colors = MaterialTheme.colorScheme
    val assessment = remember(activeAnalysis) { activeAnalysis.effectiveAssessment() }
    val allItems = activeAnalysis.output?.items.orEmpty()
    val majors = remember(allItems) { allItems.filter { it.kind == "major" } }
    val minors = remember(allItems) { allItems.filter { it.kind == "minor" } }
    val compatibles = remember(allItems) { allItems.filter { it.kind == "compatible" } }
    val unassigned = remember(allItems) { allItems.filter { it.kind == "unassigned" } }

    var showMinors by remember(activeAnalysis.id) { mutableStateOf(false) }
    var showCompatibles by remember(activeAnalysis.id) { mutableStateOf(false) }
    var showUnassigned by remember(activeAnalysis.id) { mutableStateOf(false) }
    var highlightedDecisionId by remember(activeAnalysis.id) { mutableStateOf<String?>(null) }

    // Choices are strictly bound to this analysis stepId.
    fun findChoice(itemId: String): ForgeChoice? =
        draft.choices.firstOrNull { it.id == itemId && it.stepId == activeAnalysis.id }

    fun updateChoice(itemId: String, choiceKind: String, comment: String = "") {
        val others = draft.choices.filterNot { it.id == itemId && it.stepId == activeAnalysis.id }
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
        ui.onAnchor(ForgeAnchor(sectionId = "decision", blockId = itemId))
    }

    val resolvedMajorCount = majors.count { item ->
        val c = findChoice(item.id)
        c != null && isBlendChoiceDecided(c)
    }

    val decisionRequesters = remember(activeAnalysis.id, majors) {
        majors.associate { it.id to BringIntoViewRequester() }
    }

    LaunchedEffect(ui.missingTarget, activeAnalysis.id) {
        val target = ui.missingTarget ?: return@LaunchedEffect
        if (target.sectionId != "decision") return@LaunchedEffect
        val targetId = target.itemId?.takeIf { it in decisionRequesters }
            ?: majors.firstOrNull { item ->
                val c = findChoice(item.id)
                c == null || !isBlendChoiceDecided(c)
            }?.id
            ?: majors.firstOrNull()?.id
        if (targetId != null) {
            highlightedDecisionId = targetId
            decisionRequesters[targetId]?.bringIntoView()
        }
        ui.consumeTarget()
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (isShowingPreviousRound) {
            Text(
                text = stringResource(R.string.forge_work_analysis_prev_round, roundIndex),
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = colors.primary,
            )
        }

        ForgeReviewRoundSelector(
            steps = usableAnalyses,
            selectedId = activeAnalysis.id,
            onSelect = { onChange(draft.copy(analysisId = it)) },
        )

        ForgeReviewStepWarnings(step = activeAnalysis)

        if (allItems.isEmpty()) {
            Text(
                text = stringResource(
                    when {
                        assessment.canConcludeEmpty -> R.string.forge_work_blend_no_conflicts
                        assessment.incomplete -> R.string.forge_work_analysis_incomplete
                        else -> R.string.forge_work_analysis_unverifiable
                    },
                ),
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 21.sp),
                color = colors.onSurfaceVariant,
            )
        }

        if (majors.isNotEmpty()) {
            ForgeInputGroupHeader(
                title = stringResource(R.string.forge_work_blend_conflicts_heading),
                subtitle = "$resolvedMajorCount/${majors.size}",
            )
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                majors.forEach { item ->
                    val requester = decisionRequesters[item.id]
                    ForgeBlendIssueBlock(
                        item = item,
                        allItems = allItems,
                        sources = draft.sources,
                        styles = styles,
                        primaryBlocks = primaryBlocks,
                        currentChoice = findChoice(item.id),
                        allChoicesForAnalysis = draft.choices.filter { it.stepId == activeAnalysis.id },
                        highlighted = highlightedDecisionId == item.id,
                        onChoose = { kind, comment ->
                            if (highlightedDecisionId == item.id) highlightedDecisionId = null
                            updateChoice(item.id, kind, comment)
                        },
                        modifier = if (requester != null) Modifier.bringIntoViewRequester(requester) else Modifier,
                    )
                }
            }
        }

        // Collapsible Compatible / Minor / Unassigned rows
        Column(modifier = Modifier.fillMaxWidth()) {
            var shownSummaryRows = 0
            if (compatibles.isNotEmpty()) {
                ForgeInputSettingRow(
                    title = stringResource(R.string.forge_work_blend_compat_row, compatibles.size),
                    value = stringResource(if (showCompatibles) R.string.forge_work_collapse else R.string.forge_work_view_details),
                    expandedState = showCompatibles,
                    showTopDivider = shownSummaryRows++ > 0,
                    onClick = { showCompatibles = !showCompatibles },
                )
                if (showCompatibles) {
                    SelectionContainer {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp, bottom = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            compatibles.forEach { item ->
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = item.title,
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                        color = colors.onSurface,
                                    )
                                    if (item.reason.isNotBlank()) {
                                        Text(
                                            text = item.reason,
                                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 19.sp),
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (minors.isNotEmpty()) {
                ForgeInputSettingRow(
                    title = stringResource(R.string.forge_work_blend_minor_row, minors.size),
                    value = stringResource(if (showMinors) R.string.forge_work_collapse else R.string.forge_work_view_details),
                    expandedState = showMinors,
                    showTopDivider = shownSummaryRows++ > 0,
                    onClick = { showMinors = !showMinors },
                )
                if (showMinors) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp, bottom = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        minors.forEach { item ->
                            val provisional = item.details["provisionalChoice"]?.takeIf { it.isNotBlank() }
                            val effectiveChoice = findChoice(item.id)
                                ?: provisional?.let { ForgeChoice(id = item.id, choice = it, stepId = activeAnalysis.id) }
                            ForgeBlendIssueBlock(
                                item = item,
                                allItems = allItems,
                                sources = draft.sources,
                                styles = styles,
                                primaryBlocks = primaryBlocks,
                                currentChoice = effectiveChoice,
                                allChoicesForAnalysis = draft.choices.filter { it.stepId == activeAnalysis.id },
                                highlighted = false,
                                onChoose = { kind, comment -> updateChoice(item.id, kind, comment) },
                            )
                        }
                    }
                }
            }

            if (unassigned.isNotEmpty()) {
                ForgeInputSettingRow(
                    title = stringResource(R.string.forge_work_blend_unassigned_row, unassigned.size),
                    value = stringResource(if (showUnassigned) R.string.forge_work_collapse else R.string.forge_work_view_details),
                    expandedState = showUnassigned,
                    showTopDivider = shownSummaryRows++ > 0,
                    onClick = { showUnassigned = !showUnassigned },
                )
                if (showUnassigned) {
                    SelectionContainer {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp, bottom = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            unassigned.forEach { item ->
                                Text(
                                    text = "• ${item.title}${if (item.proposal.isNotBlank()) "：${item.proposal}" else ""}",
                                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 21.sp),
                                    color = colors.onSurface,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class BlendSideDisplay(
    val sourceNum: Int,
    val name: String,
    val text: String,
    val isQuoteFallback: Boolean,
)

@Composable
private fun ForgeBlendIssueBlock(
    item: ForgeItem,
    allItems: List<ForgeItem>,
    sources: List<ForgeSource>,
    styles: List<DistillStyleSummary>,
    primaryBlocks: List<DistillBlock>,
    currentChoice: ForgeChoice?,
    allChoicesForAnalysis: List<ForgeChoice>,
    highlighted: Boolean,
    onChoose: (choice: String, comment: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val corner = LocalDesign.current.corner
    val unnamedBlock = stringResource(R.string.forge_work_unnamed_block)
    var pendingSkipConfirm by remember(item.id, currentChoice?.choice) { mutableStateOf(false) }

    // Group evidence by source index (1 = primary, >1 = incoming).
    val groupedSides: List<BlendSideDisplay> = item.evidence
        .groupBy { it.source }
        .toSortedMap()
        .mapNotNull { (srcNum, evList) ->
            val srcObj = sources.getOrNull(srcNum - 1)
            val name = if (srcObj != null) {
                forgeSourceDisplayName(srcObj, styles)
            } else {
                stringResource(R.string.forge_work_source_index, srcNum)
            }
            val sampleText = evList.mapNotNull { it.sample.trim().takeIf(String::isNotEmpty) }.joinToString("\n")
            val verifiedQuote = evList
                .filter { it.start >= 0 }
                .mapNotNull { it.quote.trim().takeIf(String::isNotEmpty) }
                .joinToString("\n")
            val anyQuote = evList.mapNotNull { it.quote.trim().takeIf(String::isNotEmpty) }.joinToString("\n")
            when {
                sampleText.isNotEmpty() -> BlendSideDisplay(srcNum, name, sampleText, isQuoteFallback = false)
                verifiedQuote.isNotEmpty() -> BlendSideDisplay(srcNum, name, verifiedQuote, isQuoteFallback = true)
                anyQuote.isNotEmpty() -> BlendSideDisplay(srcNum, name, anyQuote, isQuoteFallback = true)
                else -> null
            }
        }

    val primarySide = groupedSides.firstOrNull { it.sourceNum == 1 }
    val incomingSides = groupedSides.filter { it.sourceNum != 1 }
    val multipleIncoming = incomingSides.size > 1

    // Same-block items affected when user picks "都不要" (skip), & ForgeReview.kt:911
    val sameBlockOthers = remember(item.id, item.targets, allItems) {
        if (item.targets.isEmpty()) emptyList()
        else allItems.filter { other -> other.id != item.id && other.targets.any { it in item.targets } }
    }
    val targetBlockTitle = remember(item.targets, primaryBlocks, unnamedBlock) {
        item.targets.firstOrNull()?.let { tid ->
            primaryBlocks.firstOrNull { it.id == tid }?.let { forgeInputBlockTitle(it.title, it.key, unnamedBlock) }
        } ?: unnamedBlock
    }
    val hasExplicitAdoptConflictOnBlock = remember(sameBlockOthers, allChoicesForAnalysis) {
        val otherIds = sameBlockOthers.mapTo(HashSet()) { it.id }
        allChoicesForAnalysis.any { c -> c.id in otherIds && c.choice in setOf("adopt", "custom") }
    }

    // Whitelisted escalation / lock cue via ForgePresentation ONLY
    val allowedMeta = remember(item.kind) {
        ForgePresentation.allowedKeys("blend", "analyze_blend", item.kind)
    }
    val metaChips = buildList<String> {
        if ("escalated" in allowedMeta) {
            item.details["escalated"]?.let { v ->
                ForgePresentation.valueRes("escalated", v)?.let { add(stringResource(it)) }
            }
        }
        if ("locked" in allowedMeta) {
            item.details["locked"]?.let { v ->
                val label = ForgePresentation.keyRes("locked")?.let { stringResource(it) }
                val valText = ForgePresentation.valueRes("locked", v)?.let { stringResource(it) }
                if (valText != null) {
                    add(if (label != null) "$label · $valText" else valText)
                }
            }
        }
    }

    val pickBg = forgeInputSelectionTint(colors)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (highlighted) {
                    Modifier
                        .clip(RoundedCornerShape(corner))
                        .background(pickBg)
                        .padding(8.dp)
                } else {
                    Modifier
                },
            ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = item.title,
            style = MaterialTheme.typography.titleSmall.copy(
                fontSize = 15.sp,
                lineHeight = 21.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = colors.onSurface,
            modifier = Modifier.fillMaxWidth(),
        )

        if (metaChips.isNotEmpty()) {
            Text(
                text = metaChips.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp),
                color = colors.onSurfaceVariant,
            )
        }

        if (item.reason.isNotBlank()) {
            Text(
                text = item.reason,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.5.sp, lineHeight = 20.sp),
                color = colors.onSurfaceVariant,
            )
        }

        // Side-by-side comparison (.two): tap whichever passage you prefer
        if (primarySide != null && incomingSides.size == 1) {
            val rightSide = incomingSides.first()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ForgeBlendSideTile(
                    name = primarySide.name,
                    text = primarySide.text,
                    subtitle = if (primarySide.isQuoteFallback) stringResource(R.string.forge_work_blend_quote_tag) else null,
                    selected = currentChoice?.choice == "keep_primary",
                    onClick = {
                        pendingSkipConfirm = false
                        onChoose("keep_primary", "")
                    },
                    modifier = Modifier.weight(1f),
                )
                ForgeBlendSideTile(
                    name = rightSide.name,
                    text = rightSide.text,
                    subtitle = if (rightSide.isQuoteFallback) stringResource(R.string.forge_work_blend_quote_tag) else null,
                    proposalHint = item.proposal.takeIf { it.isNotBlank() && it != rightSide.text },
                    selected = currentChoice?.choice == "adopt",
                    onClick = {
                        pendingSkipConfirm = false
                        onChoose("adopt", "")
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        } else if (groupedSides.isNotEmpty()) {
            // Multiple incoming sources or single-sided evidence: never assume any incoming column equals combined proposal.
            val pairs = groupedSides.chunked(2)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                pairs.forEach { rowSides ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        rowSides.forEach { side ->
                            val isPrimaryCol = side.sourceNum == 1
                            val customTextForSide = stringResource(
                                R.string.forge_work_blend_custom_side_prefix,
                                side.name,
                                side.text.replace('\n', ' ').take(120),
                            )
                            val isSelected = if (isPrimaryCol) {
                                currentChoice?.choice == "keep_primary"
                            } else if (!multipleIncoming) {
                                currentChoice?.choice == "adopt"
                            } else {
                                currentChoice?.choice == "custom" && currentChoice.comment == customTextForSide
                            }
                            ForgeBlendSideTile(
                                name = side.name,
                                text = side.text,
                                subtitle = if (side.isQuoteFallback) stringResource(R.string.forge_work_blend_quote_tag) else null,
                                selected = isSelected,
                                onClick = {
                                    pendingSkipConfirm = false
                                    when {
                                        isPrimaryCol -> onChoose("keep_primary", "")
                                        !multipleIncoming -> onChoose("adopt", "")
                                        else -> onChoose("custom", customTextForSide)
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (rowSides.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
            if ((multipleIncoming || incomingSides.isEmpty()) && item.proposal.isNotBlank()) {
                ForgeBlendSideTile(
                    name = stringResource(R.string.forge_work_blend_adopt_proposal),
                    text = item.proposal,
                    subtitle = null,
                    selected = currentChoice?.choice == "adopt",
                    onClick = {
                        pendingSkipConfirm = false
                        onChoose("adopt", "")
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            // No evidence sides returned: still expose clear explicit choices
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ForgeInputChip(
                    label = stringResource(R.string.forge_work_blend_choice_keep),
                    selected = currentChoice?.choice == "keep_primary",
                    onClick = {
                        pendingSkipConfirm = false
                        onChoose("keep_primary", "")
                    },
                )
                ForgeInputChip(
                    label = stringResource(R.string.forge_work_blend_choice_adopt),
                    selected = currentChoice?.choice == "adopt",
                    onClick = {
                        pendingSkipConfirm = false
                        onChoose("adopt", "")
                    },
                )
            }
            if (item.proposal.isNotBlank()) {
                Text(
                    text = item.proposal,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.5.sp, lineHeight = 20.sp),
                    color = colors.onSurfaceVariant,
                )
            }
        }

        // Secondary action row (.pf): "我来写" and "都不要"
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            val isCustom = currentChoice?.choice == "custom"
            val isSkip = currentChoice?.choice == "skip"
            Box(
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(role = Role.Button) {
                        pendingSkipConfirm = false
                        onChoose("custom", currentChoice?.comment.orEmpty())
                    }
                    .padding(horizontal = 2.dp, vertical = 6.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = stringResource(R.string.forge_work_blend_choice_custom),
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = if (isCustom) colors.primary else colors.onSurfaceVariant,
                )
            }
            Box(
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(role = Role.Button) {
                        if (!isSkip && sameBlockOthers.isNotEmpty()) {
                            pendingSkipConfirm = !pendingSkipConfirm
                        } else {
                            pendingSkipConfirm = false
                            onChoose("skip", "")
                        }
                    }
                    .padding(horizontal = 2.dp, vertical = 6.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = stringResource(R.string.forge_work_blend_choice_skip),
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = if (isSkip) colors.primary else colors.onSurfaceVariant,
                )
            }
        }

        // Pre-confirm notice before choosing "都不要" when same block has other items
        if (pendingSkipConfirm && sameBlockOthers.isNotEmpty()) {
            val affectedNames = sameBlockOthers.joinToString("、") { it.title }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(corner))
                    .background(colors.surfaceContainerLow)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(
                        R.string.forge_work_blend_skip_confirm_msg,
                        targetBlockTitle,
                        sameBlockOthers.size,
                        affectedNames,
                    ),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 19.sp),
                    color = colors.onSurface,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ForgeInputChip(
                        label = stringResource(R.string.forge_work_blend_skip_confirm_btn),
                        selected = true,
                        onClick = {
                            pendingSkipConfirm = false
                            onChoose("skip", "")
                        },
                    )
                    ForgeInputChip(
                        label = stringResource(R.string.forge_work_cancel),
                        selected = false,
                        onClick = { pendingSkipConfirm = false },
                    )
                }
            }
        }

        // Post-selection feedback for "都不要" (skip) showing original-kept block & un-adopted siblings
        if (currentChoice?.choice == "skip") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(corner))
                    .background(colors.surfaceContainerLow)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.forge_work_blend_skip_block_kept, targetBlockTitle),
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = colors.onSurface,
                )
                if (sameBlockOthers.isNotEmpty()) {
                    Text(
                        text = stringResource(
                            R.string.forge_work_blend_skip_affected_list,
                            sameBlockOthers.joinToString("、") { it.title },
                        ),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = colors.onSurfaceVariant,
                    )
                }
                if (hasExplicitAdoptConflictOnBlock) {
                    Text(
                        text = stringResource(R.string.forge_work_blend_skip_conflict_warn),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                        color = colors.error,
                    )
                }
            }
        }

        // Custom rule input ("我来写"): non-blank required to count as resolved
        if (currentChoice?.choice == "custom") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ForgeInputTextField(
                    value = currentChoice.comment,
                    onValueChange = { onChoose("custom", it) },
                    placeholder = stringResource(R.string.forge_work_blend_custom_hint),
                    minLines = 1,
                    maxLines = 3,
                )
                if (currentChoice.comment.isBlank()) {
                    Text(
                        text = stringResource(R.string.forge_work_blend_custom_need_text),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                        color = colors.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun ForgeBlendSideTile(
    name: String,
    text: String,
    subtitle: String?,
    selected: Boolean,
    onClick: () -> Unit,
    proposalHint: String? = null,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val corner = LocalDesign.current.corner
    val shape = RoundedCornerShape(corner)
    val bg = if (selected) forgeInputSelectionTint(colors) else Color.Transparent

    Column(
        modifier = modifier
            .clip(shape)
            .background(bg)
            .clickable(role = Role.RadioButton, onClick = onClick),
    ) {
        // 2.5dp top indicator bar matching style.css `.two button[aria-pressed=true]`
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.5.dp)
                .background(if (selected) colors.primary else Color.Transparent),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 9.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            SelectionContainer {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 14.5.sp,
                        lineHeight = 23.sp,
                        fontFamily = FontFamily.Serif,
                    ),
                    color = colors.onSurface,
                )
            }
            if (!proposalHint.isNullOrBlank()) {
                Text(
                    text = proposalHint,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp),
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

// ---- Compare ----

@Composable
internal fun ForgeCompareWork(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styles: List<DistillStyleSummary>,
    steps: List<ForgeStep>,
    busy: Boolean,
    onCommand: (String, ForgeCommand) -> Unit,
    ui: ForgeWorkUi,
) {
    val colors = MaterialTheme.colorScheme
    val compareAttempts = remember(steps) { steps.latestUnitAttempts(setOf("compare")) }
    val latestCompareAttempt = compareAttempts.lastOrNull()
    val usableCompares = remember(steps) { steps.usableAnalyses(setOf("compare")) }
    val activeCompare = remember(steps, draft.analysisId, usableCompares, ui.hydrationStates) {
        steps.pickActiveAnalysis(draft, usableCompares, setOf("compare"), ui.hydrationStates)
    }
    val writeSteps = remember(steps) {
        steps.latestUnitAttempts(setOf("write", "rewrite"))
    }

    // Read & persist activeTab across both input work copy and activeCompare step copy so ForgeActions stays in sync.
    val activeTab = if (ui.workFor(null).activeTab == 1) 1 else 0
    fun selectTab(nextTab: Int) {
        ui.updateWork(null) { it.copy(activeTab = nextTab) }
        if (activeCompare != null) {
            ui.updateWork(activeCompare.id) { it.copy(activeTab = nextTab) }
        }
        ui.onAnchor(ForgeAnchor(sectionId = if (nextTab == 1) "trial" else "compare"))
    }

    var focusExpanded by remember(draft.direction.isNotBlank()) { mutableStateOf(draft.direction.isNotBlank()) }
    var selectedDimId by remember(activeCompare?.id) { mutableStateOf<String?>(null) }
    var primaryPickerSheetOpen by remember { mutableStateOf(false) }
    val transferPrimaryOverride = activeCompare?.let { ui.workFor(it.id).transferPrimary }

    LaunchedEffect(ui.missingTarget) {
        val target = ui.missingTarget ?: return@LaunchedEffect
        if (target.sectionId == "tasks" && activeTab != 1) {
            selectTab(1)
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Latest compare failure banner at top (matching app.js case 7)
        if (activeTab == 0 && latestCompareAttempt != null && latestCompareAttempt.isFailedOrStoppedOrUnconfirmed()) {
            ForgeReviewErrorBanner(step = latestCompareAttempt)
        }

        // 1. Multi-style selector ("比哪几份  再加一份")
        ForgeSourcesSection(
            title = stringResource(R.string.forge_work_compare_sources_title),
            sources = draft.sources,
            styles = styles,
            allowMultiple = true,
            showSourceNumber = true,
            onSourcesChange = { onChange(draft.copy(sources = it)) },
            ui = ui,
            addLabel = if (draft.sources.size >= 2) {
                stringResource(R.string.forge_work_add_another)
            } else {
                stringResource(R.string.forge_work_add_material)
            },
        )

        // 2. 32dp Segmented Tab Bar: Style analysis / Same-question trial
        ForgeInputSegmentedBar(
            labels = listOf(
                stringResource(R.string.forge_work_compare_tab_analysis),
                stringResource(R.string.forge_work_compare_tab_trial),
            ),
            selectedIndex = activeTab,
            onSelect = ::selectTab,
        )

        if (activeTab == 0) {
            // Optional focus direction row
            Column(modifier = Modifier.fillMaxWidth()) {
                ForgeInputSettingRow(
                    title = stringResource(R.string.forge_work_compare_focus_row),
                    value = draft.direction.trim().ifBlank { stringResource(R.string.forge_work_compare_focus_all) },
                    expandedState = focusExpanded,
                    showTopDivider = false,
                    onClick = { focusExpanded = !focusExpanded },
                )
                if (focusExpanded) {
                    ForgeInputTextField(
                        value = draft.direction,
                        onValueChange = { onChange(draft.copy(direction = it)) },
                        placeholder = stringResource(R.string.forge_work_compare_focus_hint),
                        singleLine = true,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }

            if (latestCompareAttempt != null && latestCompareAttempt.isRunningOrQueued()) {
                Text(
                    text = stringResource(R.string.forge_work_analysis_running),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                    color = colors.onSurfaceVariant,
                )
            } else if (latestCompareAttempt != null &&
                !latestCompareAttempt.isFailedOrStoppedOrUnconfirmed() &&
                activeCompare == null
            ) {
                val assess = latestCompareAttempt.effectiveAssessment()
                Text(
                    text = stringResource(
                        if (assess.incomplete) R.string.forge_work_analysis_incomplete
                        else R.string.forge_work_analysis_unverifiable,
                    ),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                    color = colors.onSurfaceVariant,
                )
            }

            if (activeCompare != null) {
                val compareWork = ui.workFor(activeCompare.id)
                val transferIds = compareWork.transferIds
                val assessment = remember(activeCompare) { activeCompare.effectiveAssessment() }
                val usableIds = remember(assessment) { assessment.usableItemIds.toSet() }
                val dimensions = remember(activeCompare) {
                    activeCompare.output?.items?.filter { it.kind == "dimension" }.orEmpty()
                }
                val isPrevRound = latestCompareAttempt != null && latestCompareAttempt.id != activeCompare.id
                val roundIndex = (usableCompares.indexOfFirst { it.id == activeCompare.id } + 1).coerceAtLeast(1)

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (isPrevRound) {
                        Text(
                            text = stringResource(R.string.forge_work_analysis_prev_round, roundIndex),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = colors.primary,
                        )
                    }

                    ForgeReviewRoundSelector(
                        steps = usableCompares,
                        selectedId = activeCompare.id,
                        onSelect = { onChange(draft.copy(analysisId = it)) },
                    )

                    ForgeReviewStepWarnings(step = activeCompare)

                    if (dimensions.isEmpty()) {
                        Text(
                            text = stringResource(
                                when {
                                    assessment.canConcludeEmpty -> R.string.forge_work_compare_no_dims
                                    assessment.incomplete -> R.string.forge_work_analysis_incomplete
                                    else -> R.string.forge_work_analysis_unverifiable
                                },
                            ),
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
                            color = colors.onSurfaceVariant,
                        )
                    } else {
                        ForgeInputGroupHeader(
                            title = stringResource(R.string.forge_work_compare_dims_heading),
                            subtitle = stringResource(R.string.forge_work_compare_dims_hint),
                        )

                        // Single horizontal scrollable row of concise dimension chips (reports/8 #29)
                        if (dimensions.size > 1) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                ForgeInputChip(
                                    label = stringResource(R.string.forge_work_compare_all_dims),
                                    selected = selectedDimId == null,
                                    onClick = { selectedDimId = null },
                                )
                                dimensions.forEach { dim ->
                                    val shortTitle = dim.title.substringBefore('（').substringBefore('(').trim()
                                        .ifBlank { dim.title }
                                    ForgeInputChip(
                                        label = shortTitle,
                                        selected = selectedDimId == dim.id,
                                        onClick = { selectedDimId = dim.id },
                                    )
                                }
                            }
                        }

                        val maxSourceInDims = remember(dimensions) {
                            dimensions.maxOfOrNull { dim -> dim.evidence.maxOfOrNull { it.source } ?: 0 } ?: 0
                        }
                        val sourceCount = maxOf(draft.sources.size, maxSourceInDims)
                        if (sourceCount > 2) {
                            Text(
                                text = stringResource(R.string.forge_work_compare_swipe_more, sourceCount),
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                                color = colors.onSurfaceVariant,
                            )
                        }

                        val shownDims = if (selectedDimId == null) dimensions else dimensions.filter { it.id == selectedDimId }
                        Column(modifier = Modifier.fillMaxWidth()) {
                            shownDims.forEachIndexed { idx, dim ->
                                val canSelect = dim.id in usableIds
                                val checked = canSelect && dim.id in transferIds
                                ForgeCompareDimensionRow(
                                    dim = dim,
                                    sourceCount = sourceCount,
                                    sources = draft.sources,
                                    styles = styles,
                                    checked = checked,
                                    enabled = canSelect,
                                    showTopDivider = idx > 0,
                                    onToggle = {
                                        if (!canSelect) return@ForgeCompareDimensionRow
                                        ui.updateWork(activeCompare.id) { w ->
                                            val next = if (checked) w.transferIds - dim.id else w.transferIds + dim.id
                                            w.copy(transferIds = next)
                                        }
                                        ui.onAnchor(ForgeAnchor(sectionId = "compare", blockId = dim.id))
                                    },
                                )
                            }
                        }

                        // Transfer primary preview & fallback picker when dimensions are checked
                        val selectedTransfer = transferIds.filter { it in usableIds }
                        if (selectedTransfer.isNotEmpty()) {
                            val defaultPrimary = remember(draft.sources, styles) {
                                draft.sources.firstOrNull { src ->
                                    src.kind == "style" &&
                                        src.stepId.isNullOrBlank() &&
                                        src.styleId.isNotBlank() &&
                                        styles.any { it.id == src.styleId }
                                }
                            }
                            val effectivePrimary = transferPrimaryOverride?.takeIf { ov ->
                                styles.any { it.id == ov.styleId }
                            } ?: defaultPrimary

                            ForgeCompareTransferPrimaryRow(
                                effectivePrimary = effectivePrimary,
                                styles = styles,
                                busy = busy,
                                onPickPrimary = { primaryPickerSheetOpen = true },
                            )
                        }
                    }
                }
            }
        } else {
            // Tab 1: Controlled same-question trial
            ForgeTaskSection(
                draft = draft,
                onChange = onChange,
                styleIdForBank = draft.sources.firstOrNull { it.kind == "style" }?.styleId?.takeIf { it.isNotBlank() },
                showIdentityConfig = true,
                compactDefault = false,
                ui = ui,
            )

            if (writeSteps.isNotEmpty()) {
                val taskMap = remember(draft.tasks) { draft.tasks.associateBy { it.id } }
                val byTask = remember(writeSteps) { writeSteps.groupBy { it.taskId ?: it.unitKey } }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    byTask.forEach { (taskId, taskSteps) ->
                        val title = taskMap[taskId]?.title?.ifBlank { taskMap[taskId]?.prompt?.take(28) }
                            ?: stringResource(R.string.forge_work_task_row_label)
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontSize = 15.sp,
                                        lineHeight = 21.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    color = colors.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = {
                                        onCommand("runs", forgeCmd(action = "rewrite", taskIds = listOf(taskId)))
                                    },
                                    enabled = !busy && taskId in taskMap,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = stringResource(R.string.forge_work_compare_rewrite),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }

                            val latestBySource = taskSteps
                                .groupBy { it.source ?: 1 }
                                .mapValues { (_, list) -> list.last() }
                                .toSortedMap()
                            latestBySource.entries.forEachIndexed { idx, (srcIdx, step) ->
                                if (idx > 0) {
                                    HorizontalDivider(
                                        thickness = 0.65.dp,
                                        color = colors.outlineVariant.copy(alpha = 0.65f),
                                    )
                                }
                                val srcObj = draft.sources.getOrNull(srcIdx - 1)
                                val label = if (srcObj != null) {
                                    forgeSourceDisplayName(srcObj, styles)
                                } else {
                                    stringResource(R.string.forge_work_source_index, srcIdx)
                                }
                                ForgeTrialPieceBlock(label = label, step = step, stale = false)
                            }
                        }
                    }
                }
            }
        }
    }

    if (primaryPickerSheetOpen && activeCompare != null) {
        ForgeComparePrimaryPickerSheet(
            compareSources = draft.sources.filter {
                it.kind == "style" && it.stepId.isNullOrBlank() && styles.any { s -> s.id == it.styleId }
            },
            allStyles = styles,
            selectedStyleId = transferPrimaryOverride?.styleId,
            onDismiss = { primaryPickerSheetOpen = false },
            onSelect = { pickedSource ->
                ui.updateWork(activeCompare.id) { it.copy(transferPrimary = pickedSource) }
                primaryPickerSheetOpen = false
            },
        )
    }
}

@Composable
private fun ForgeCompareDimensionRow(
    dim: ForgeItem,
    sourceCount: Int,
    sources: List<ForgeSource>,
    styles: List<DistillStyleSummary>,
    checked: Boolean,
    enabled: Boolean,
    showTopDivider: Boolean,
    onToggle: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var detailsExpanded by remember(dim.id) { mutableStateOf(false) }
    val bySource = remember(dim.evidence) { dim.evidence.groupBy { it.source } }
    val hasWhitelistedDetails = remember(dim.details) {
        val allowed = ForgePresentation.allowedKeys("compare", "compare", dim.kind)
        dim.details.any { (k, v) -> k in allowed && v.isNotBlank() && ForgePresentation.keyRes(k) != null }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        if (showTopDivider) {
            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.8f))
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(if (enabled) 1f else 0.55f)
                .clickable(enabled = enabled, role = Role.Checkbox, onClick = onToggle)
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
                modifier = Modifier.padding(top = 1.dp).size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = dim.title,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = colors.onSurface,
                )

                // Side-by-side per-source columns (1fr 1fr for 2 sources; horizontal scroll for 3+ sources)
                if (sourceCount <= 2) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        for (srcIdx in 1..sourceCount.coerceAtLeast(1)) {
                            ForgeCompareSourceColumn(
                                srcIdx = srcIdx,
                                sources = sources,
                                styles = styles,
                                obsList = bySource[srcIdx].orEmpty(),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        for (srcIdx in 1..sourceCount) {
                            ForgeCompareSourceColumn(
                                srcIdx = srcIdx,
                                sources = sources,
                                styles = styles,
                                obsList = bySource[srcIdx].orEmpty(),
                                modifier = Modifier.width(156.dp),
                            )
                        }
                    }
                }

                if (hasWhitelistedDetails) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .clickable(role = Role.Button) { detailsExpanded = !detailsExpanded }
                            .padding(vertical = 2.dp),
                    ) {
                        Text(
                            text = stringResource(
                                if (detailsExpanded) R.string.forge_work_collapse
                                else R.string.forge_work_compare_details_toggle,
                            ),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = colors.primary,
                        )
                    }
                    if (detailsExpanded) {
                        ForgeReviewWhitelistedDetails(
                            method = "compare",
                            stepKind = "compare",
                            item = dim,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ForgeCompareSourceColumn(
    srcIdx: Int,
    sources: List<ForgeSource>,
    styles: List<DistillStyleSummary>,
    obsList: List<ForgeEvidence>,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val srcObj = sources.getOrNull(srcIdx - 1)
    val srcLabel = if (srcObj != null) {
        forgeSourceDisplayName(srcObj, styles)
    } else {
        stringResource(R.string.forge_work_source_index, srcIdx)
    }
    val allNotCovered = obsList.isEmpty() || obsList.all { ev ->
        ev.quote.isBlank() && (ev.finding.isBlank() || ev.finding == "not_covered")
    }

    SelectionContainer(modifier = modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = srcLabel,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp),
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (allNotCovered) {
                Text(
                    text = stringResource(R.string.forge_work_not_covered),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.5.sp, lineHeight = 20.sp),
                    color = colors.onSurfaceVariant,
                )
            } else {
                obsList.forEach { ev ->
                    if (ev.finding.isNotBlank() && ev.finding != "not_covered") {
                        Text(
                            text = ev.finding,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 21.sp),
                            color = colors.onSurface,
                        )
                    }
                    if (ev.quote.isNotBlank()) {
                        if (ev.start >= 0) {
                            Text(
                                text = "「${ev.quote}」",
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontSize = 13.5.sp,
                                    lineHeight = 20.sp,
                                    fontFamily = FontFamily.Serif,
                                ),
                                color = colors.onSurfaceVariant,
                            )
                        } else {
                            Text(
                                text = stringResource(R.string.forge_work_compare_unverified_quote),
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp),
                                color = colors.onSurfaceVariant,
                            )
                        }
                    } else if (ev.start < 0 && ev.finding != "not_covered") {
                        Text(
                            text = stringResource(R.string.forge_work_compare_unverified_quote),
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ForgeCompareTransferPrimaryRow(
    effectivePrimary: ForgeSource?,
    styles: List<DistillStyleSummary>,
    busy: Boolean,
    onPickPrimary: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(LocalDesign.current.corner))
            .background(colors.surfaceContainerLow)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (effectivePrimary != null) {
            val primaryName = forgeSourceDisplayName(effectivePrimary, styles)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.forge_work_compare_transfer_primary, primaryName),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                ForgeInputChip(
                    label = stringResource(R.string.forge_work_compare_transfer_change_primary),
                    selected = false,
                    enabled = !busy,
                    onClick = onPickPrimary,
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.forge_work_compare_transfer_primary_missing),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                    color = colors.error,
                    modifier = Modifier.weight(1f),
                )
                ForgeInputChip(
                    label = stringResource(R.string.forge_work_blend_pick_primary),
                    selected = true,
                    enabled = !busy && styles.isNotEmpty(),
                    onClick = onPickPrimary,
                )
            }
        }
    }
}

@Composable
private fun ForgeComparePrimaryPickerSheet(
    compareSources: List<ForgeSource>,
    allStyles: List<DistillStyleSummary>,
    selectedStyleId: String?,
    onDismiss: () -> Unit,
    onSelect: (ForgeSource) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    val compareSourceById = remember(compareSources) { compareSources.associateBy { it.styleId } }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = 14.dp)
                    .padding(bottom = 18.dp),
            ) {
                Text(
                    text = stringResource(R.string.forge_work_blend_pick_primary),
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 16.sp,
                        lineHeight = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = colors.onSurface,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    val ordered = remember(compareSources, allStyles) {
                        val inCompare = compareSources.mapNotNull { src -> allStyles.firstOrNull { it.id == src.styleId } }
                        val rest = allStyles.filter { s -> inCompare.none { it.id == s.id } }
                        inCompare + rest
                    }
                    ordered.forEachIndexed { idx, summary ->
                        val picked = summary.id == selectedStyleId
                        if (idx > 0) {
                            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.8f))
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 46.dp)
                                .background(if (picked) forgeInputSelectionTint(colors) else Color.Transparent)
                                .clickable {
                                    // Preserve original compare source's versionId/candidateId/blockIds/ranges when available.
                                    val preserved = compareSourceById[summary.id] ?: ForgeSource(
                                        styleId = summary.id,
                                        revision = summary.revision,
                                        kind = "style",
                                        name = summary.name,
                                    )
                                    onSelect(preserved)
                                }
                                .padding(horizontal = 4.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = summary.name.ifBlank { stringResource(R.string.forge_work_unnamed_style) },
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (picked) {
                                Icon(HugeIcons.Tick02, null, tint = colors.primary, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---- Temper ----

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
    ui: ForgeWorkUi,
) {
    val colors = MaterialTheme.colorScheme
    val primarySource = draft.sources.firstOrNull()?.takeIf { it.kind == "style" }
    val primaryStyleId = primarySource?.styleId?.takeIf { it.isNotBlank() }
    val primaryData = rememberForgeStyleData(primarySource, loadExtra = false)

    val genTaskSteps = remember(steps) {
        steps.latestUnitAttempts(setOf("generate_tasks"))
    }
    val latestGenAttempt = genTaskSteps.lastOrNull()
    val latestGenTasks = remember(genTaskSteps) {
        genTaskSteps.lastOrNull { it.status in setOf("done", "partial") && !it.output?.tasks.isNullOrEmpty() }
            ?.output?.tasks.orEmpty()
    }
    val unloadedGenTasks = remember(latestGenTasks, draft.tasks) {
        val existingIds = draft.tasks.mapTo(HashSet()) { it.id }
        latestGenTasks.filterNot { it.id in existingIds }
    }

    val writeSteps = remember(steps) {
        steps.latestUnitAttempts(setOf("write", "rewrite"))
    }
    val diagnoseAttempts = remember(steps) { steps.latestUnitAttempts(setOf("diagnose")) }
    val latestDiagnoseAttempt = diagnoseAttempts.lastOrNull()
    val usableDiagnoses = remember(steps) { steps.usableAnalyses(setOf("diagnose")) }
    val activeDiagnose = remember(steps, draft.analysisId, usableDiagnoses, ui.hydrationStates) {
        steps.pickActiveAnalysis(draft, usableDiagnoses, setOf("diagnose"), ui.hydrationStates)
    }
    val retestAnchorStep = remember(steps) {
        steps.latestUnitAttempts(setOf("revise_and_retest")).lastOrNull { it.status in setOf("done", "partial") }
    }
    val activeResult = remember(steps, draft.resultId, ui.hydrationStates) {
        steps.resolveTerminalResult(draft, ui.hydrationStates)
    }
    val latestDiagSeq = activeDiagnose?.seq ?: -1L
    val resultIsNewest = steps.isResultStage(activeResult, latestDiagSeq)

    var inputsExpanded by remember { mutableStateOf(false) }
    val findingBringIntoView = remember { BringIntoViewRequester() }

    LaunchedEffect(ui.missingTarget) {
        val target = ui.missingTarget ?: return@LaunchedEffect
        when (target.sectionId) {
            "sources", "tasks" -> if (resultIsNewest && !inputsExpanded) {
                inputsExpanded = true
            }
            "finding" -> {
                findingBringIntoView.bringIntoView()
                ui.consumeTarget()
            }
        }
    }

    val sourceName = primarySource?.let { forgeSourceDisplayName(it, styles) }
        ?: stringResource(R.string.forge_work_source_single_title)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (resultIsNewest) {
            ForgeReviewSummaryBar(
                text = stringResource(R.string.forge_work_temper_summary, sourceName, draft.tasks.size),
                expanded = inputsExpanded,
                onToggle = { inputsExpanded = !inputsExpanded },
            )
        }

        if (!resultIsNewest || inputsExpanded) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                ForgeSourcesSection(
                    title = stringResource(R.string.forge_work_source_single_title),
                    sources = draft.sources,
                    styles = styles,
                    allowMultiple = false,
                    onSourcesChange = { onChange(draft.copy(sources = it)) },
                    ui = ui,
                    marks = draft.marks,
                    allowedMarkKinds = listOf("lock"),
                    onMarksChange = { onChange(draft.copy(marks = it)) },
                )

                if (primarySource != null && draft.marks.isNotEmpty()) {
                    ForgeMarksSection(
                        title = stringResource(R.string.forge_work_locks_title),
                        source = primarySource,
                        marks = draft.marks,
                        allowedKinds = listOf("lock"),
                        onMarksChange = { onChange(draft.copy(marks = it)) },
                    )
                }

                ForgeTaskSection(
                    draft = draft,
                    onChange = onChange,
                    styleIdForBank = primaryStyleId,
                    showIdentityConfig = true,
                    compactDefault = draft.tasks.isNotEmpty() || activeDiagnose != null,
                    ui = ui,
                )

                // Non-destructive loader for AI-generated challenge tasks
                if (latestGenAttempt != null && latestGenAttempt.isFailedOrStoppedOrUnconfirmed()) {
                    Spacer(Modifier.height(6.dp))
                    ForgeReviewErrorBanner(step = latestGenAttempt)
                }
                if (unloadedGenTasks.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .clip(RoundedCornerShape(LocalDesign.current.corner))
                            .background(colors.surfaceContainerLow)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.forge_work_temper_gen_ready, unloadedGenTasks.size),
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                            color = colors.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        ForgeInputChip(
                            label = stringResource(R.string.forge_work_temper_gen_add),
                            selected = true,
                            onClick = {
                                val existingIds = draft.tasks.mapTo(HashSet()) { it.id }
                                val toAdd = latestGenTasks.filterNot { it.id in existingIds }
                                if (toAdd.isNotEmpty()) {
                                    onChange(draft.copy(tasks = draft.tasks + toAdd))
                                }
                            },
                        )
                    }
                }
            }
        }

        // Result comes first when newest; trialTabLabelRes uses standard tab label to avoid duplicate "复测正文"
        if (resultIsNewest) {
            ForgeResultSection(
                method = "temper",
                draft = draft,
                onChange = onChange,
                steps = steps,
                busy = busy,
                onCommand = onCommand,
                onTrial = onTrial,
                trialTabLabelRes = R.string.forge_work_tab_trial,
                ui = ui,
            )
        }

        // In-place style diff from this step's own original baseline
        val anchorOrig = retestAnchorStep?.original
        val anchorNew = retestAnchorStep?.output?.style
        if (anchorOrig != null && anchorNew != null) {
            ForgeTemperStyleDiffSection(original = anchorOrig, revised = anchorNew)
        }

        // Diagnosis attempt status & findings
        if (latestDiagnoseAttempt != null) {
            when {
                latestDiagnoseAttempt.isRunningOrQueued() -> {
                    Text(
                        text = stringResource(R.string.forge_work_analysis_running),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                        color = colors.onSurfaceVariant,
                    )
                }
                latestDiagnoseAttempt.isFailedOrStoppedOrUnconfirmed() -> {
                    ForgeReviewErrorBanner(step = latestDiagnoseAttempt)
                }
                activeDiagnose == null -> {
                    val assess = latestDiagnoseAttempt.effectiveAssessment()
                    Text(
                        text = stringResource(
                            if (assess.incomplete) R.string.forge_work_analysis_incomplete
                            else R.string.forge_work_analysis_unverifiable,
                        ),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }

        if (activeDiagnose != null) {
            ui.freshness?.takeIf { !it.fresh }?.let { stale ->
                ForgeReviewFreshnessNotice(
                    freshness = stale,
                    primaryBlocks = primaryData.resolvedBlocks,
                    tasks = draft.tasks,
                )
            }

            val diagWork = ui.workFor(activeDiagnose.id)
            val assessment = remember(activeDiagnose) { activeDiagnose.effectiveAssessment() }
            val findings = remember(activeDiagnose) {
                activeDiagnose.output?.items?.filter { it.kind == "finding" }.orEmpty()
            }
            val usableFindingIds = remember(assessment) { assessment.usableItemIds.toSet() }
            val approvedIds = diagWork.approvedIds
            val retestTaskIds = diagWork.retestTaskIds ?: draft.tasks.mapTo(LinkedHashSet()) { it.id }

            val testedCount = remember(findings, writeSteps, activeDiagnose.seq) {
                val fromDetail = findings.firstNotNullOfOrNull { it.details["completedTasks"]?.toIntOrNull() }
                fromDetail ?: writeSteps.count { it.status == "done" && it.seq <= activeDiagnose.seq }
            }
            val isPrevRound = latestDiagnoseAttempt != null && latestDiagnoseAttempt.id != activeDiagnose.id
            val roundIndex = (usableDiagnoses.indexOfFirst { it.id == activeDiagnose.id } + 1).coerceAtLeast(1)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .bringIntoViewRequester(findingBringIntoView),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isPrevRound) {
                    Text(
                        text = stringResource(R.string.forge_work_analysis_prev_round, roundIndex),
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = colors.primary,
                    )
                }

                ForgeReviewRoundSelector(
                    steps = usableDiagnoses,
                    selectedId = activeDiagnose.id,
                    onSelect = { onChange(draft.copy(analysisId = it)) },
                )

                ForgeReviewStepWarnings(step = activeDiagnose)

                if (findings.isEmpty()) {
                    // Only declare zero issues when step is complete, verified empty, and tasks were checked.
                    val emptyText = when {
                        assessment.canConcludeEmpty && testedCount > 0 ->
                            stringResource(R.string.forge_work_temper_no_issues_checked, testedCount)
                        assessment.incomplete ->
                            stringResource(R.string.forge_work_analysis_incomplete)
                        else ->
                            stringResource(R.string.forge_work_analysis_unverifiable)
                    }
                    Text(
                        text = emptyText,
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 21.sp),
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    val heading = if (testedCount > 0) {
                        stringResource(R.string.forge_work_temper_findings_heading, testedCount, findings.size)
                    } else {
                        stringResource(R.string.forge_work_temper_findings_only_heading, findings.size)
                    }
                    val selectableIds = remember(findings, usableFindingIds) {
                        findings.map { it.id }.filter { it in usableFindingIds }.toSet()
                    }
                    val allSelected = selectableIds.isNotEmpty() && selectableIds.all { it in approvedIds }

                    ForgeInputGroupHeader(
                        title = heading,
                        actionLabel = if (selectableIds.size > 1) {
                            stringResource(if (allSelected) R.string.forge_work_clear_all else R.string.forge_work_select_all)
                        } else {
                            null
                        },
                        onAction = if (selectableIds.size > 1) {
                            {
                                ui.updateWork(activeDiagnose.id) { w ->
                                    w.copy(approvedIds = if (allSelected) emptySet() else selectableIds)
                                }
                            }
                        } else {
                            null
                        },
                    )

                    Column(modifier = Modifier.fillMaxWidth()) {
                        findings.forEachIndexed { idx, finding ->
                            val usable = finding.id in usableFindingIds
                            val checked = usable && finding.id in approvedIds
                            ForgeTemperFindingRow(
                                finding = finding,
                                checked = checked,
                                enabled = usable,
                                showTopDivider = idx > 0,
                                onToggle = {
                                    if (!usable) return@ForgeTemperFindingRow
                                    ui.updateWork(activeDiagnose.id) { w ->
                                        val next = if (checked) w.approvedIds - finding.id else w.approvedIds + finding.id
                                        w.copy(approvedIds = next)
                                    }
                                    ui.onAnchor(ForgeAnchor(sectionId = "finding", blockId = finding.id))
                                },
                            )
                        }
                    }
                }

                // Retest task scope selector persisted in WorkCopy.retestTaskIds (null vs emptySet)
                if (draft.tasks.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.forge_work_temper_retest_label),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = colors.onSurfaceVariant,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            draft.tasks.forEachIndexed { idx, task ->
                                val selected = task.id in retestTaskIds
                                ForgeInputChip(
                                    label = task.title.ifBlank { "#${idx + 1}" },
                                    selected = selected,
                                    onClick = {
                                        ui.updateWork(activeDiagnose.id) { w ->
                                            val cur = w.retestTaskIds ?: draft.tasks.mapTo(LinkedHashSet()) { it.id }
                                            val next = if (selected) cur - task.id else cur + task.id
                                            w.copy(retestTaskIds = next)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // Before / After Trial Comparison paired by taskId & baseline step
        if (writeSteps.isNotEmpty() && draft.tasks.isNotEmpty()) {
            val anchorSeq = retestAnchorStep?.seq ?: activeDiagnose?.seq ?: Long.MAX_VALUE
            ForgeTemperTrialCompareSection(
                tasks = draft.tasks,
                writeSteps = writeSteps,
                anchorSeq = anchorSeq,
                hasRetestAnchor = retestAnchorStep != null,
            )
        }

        // Prior result remains reachable when viewing a newer diagnosis
        if (!resultIsNewest && activeResult != null) {
            ForgeResultSection(
                method = "temper",
                draft = draft,
                onChange = onChange,
                steps = steps,
                busy = busy,
                onCommand = onCommand,
                onTrial = onTrial,
                trialTabLabelRes = R.string.forge_work_tab_trial,
                ui = ui,
            )
        }
    }
}

@Composable
private fun ForgeTemperFindingRow(
    finding: ForgeItem,
    checked: Boolean,
    enabled: Boolean,
    showTopDivider: Boolean,
    onToggle: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var detailExpanded by remember(finding.id) { mutableStateOf(false) }

    // Whitelisted one-line human-readable reason via ForgePresentation ONLY
    val allowed = remember(finding.kind) {
        ForgePresentation.allowedKeys("temper", "diagnose", finding.kind)
    }
    val reasonParts = buildList<String> {
        if ("cause" in allowed) {
            finding.details["cause"]?.let { v ->
                ForgePresentation.valueRes("cause", v)?.let { add(stringResource(it)) }
            }
        }
        val matched = if ("matchedTasks" in allowed) {
            finding.details["matchedTasks"]?.toIntOrNull()?.takeIf { it >= 0 }
        } else null
        val completed = if ("completedTasks" in allowed) {
            finding.details["completedTasks"]?.toIntOrNull()?.takeIf { it >= 0 }
        } else null
        when {
            matched == 1 -> add(stringResource(R.string.forge_work_temper_seen_once))
            matched != null && matched >= 2 && completed != null && completed >= matched ->
                add(stringResource(R.string.forge_work_temper_seen_in_tasks, matched, completed))
            matched != null && matched >= 2 ->
                add(stringResource(R.string.forge_work_temper_seen_count, matched))
        }
        if ("hasLockedTarget" in allowed && finding.details["hasLockedTarget"] == "true") {
            ForgePresentation.valueRes("hasLockedTarget", "true")?.let { add(stringResource(it)) }
        }
        if (!enabled) {
            add(stringResource(R.string.forge_work_temper_finding_unusable))
        }
    }
    val reasonSummaryLine = reasonParts.joinToString(" · ")

    val verifiedQuotes = remember(finding.evidence) {
        finding.evidence.filter { it.start >= 0 && it.quote.isNotBlank() }.map { it.quote.trim() }.distinct()
    }
    val fallbackQuotes = remember(finding.evidence, verifiedQuotes) {
        if (verifiedQuotes.isNotEmpty()) emptyList()
        else finding.evidence.filter { it.quote.isNotBlank() }.map { it.quote.trim() }.distinct()
    }
    val extraFindings = remember(finding.evidence) {
        finding.evidence.mapNotNull { it.finding.trim().takeIf(String::isNotEmpty) }.distinct()
    }
    val hasExpandableDetail = finding.reason.isNotBlank() || extraFindings.isNotEmpty()

    Column(modifier = Modifier.fillMaxWidth()) {
        if (showTopDivider) {
            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.8f))
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(if (enabled) 1f else 0.6f)
                .clickable(enabled = enabled, role = Role.Checkbox, onClick = onToggle)
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
                modifier = Modifier.padding(top = 1.dp).size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // 1. Problem title
                Text(
                    text = finding.title,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = colors.onSurface,
                )

                // 2. Original verified quote (serif)
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        verifiedQuotes.forEach { q ->
                            Text(
                                text = "「$q」",
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontSize = 14.5.sp,
                                    lineHeight = 23.sp,
                                    fontFamily = FontFamily.Serif,
                                ),
                                color = colors.onSurfaceVariant,
                            )
                        }
                        fallbackQuotes.forEach { q ->
                            Text(
                                text = "「$q」（${stringResource(R.string.forge_work_unverified)}）",
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontSize = 14.5.sp,
                                    lineHeight = 23.sp,
                                    fontFamily = FontFamily.Serif,
                                ),
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                }

                // 3. Suggested fix
                if (finding.proposal.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            text = finding.proposal,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontSize = 14.sp,
                                lineHeight = 21.sp,
                            ),
                            color = colors.onSurface,
                        )
                    }
                }

                // 4. One-line human-readable reason (tappable to expand extra requirement detail)
                if (reasonSummaryLine.isNotBlank() || hasExpandableDetail) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (hasExpandableDetail) {
                                    Modifier.clickable(role = Role.Button) { detailExpanded = !detailExpanded }
                                } else {
                                    Modifier
                                },
                            )
                            .padding(top = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (reasonSummaryLine.isNotBlank()) {
                            Text(
                                text = reasonSummaryLine,
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                        if (hasExpandableDetail) {
                            Text(
                                text = stringResource(
                                    if (detailExpanded) R.string.forge_work_collapse
                                    else R.string.forge_work_reason_detail,
                                ),
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = colors.primary,
                            )
                        }
                    }
                }

                if (detailExpanded && hasExpandableDetail) {
                    SelectionContainer {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 2.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            if (finding.reason.isNotBlank()) {
                                Text(
                                    text = finding.reason,
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 19.sp),
                                    color = colors.onSurfaceVariant,
                                )
                            }
                            extraFindings.forEach { note ->
                                Text(
                                    text = note,
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 19.sp),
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

@Composable
private fun ForgeTemperStyleDiffSection(
    original: ForgeStyle,
    revised: ForgeStyle,
) {
    val diffs = remember(original, revised) {
        computeForgeBlockDiffs(original, revised).filter { it.status != "unchanged" }
    }
    if (diffs.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    var expanded by remember(original.revision, revised.revision) { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        ForgeInputSettingRow(
            title = stringResource(R.string.forge_work_temper_style_diff_heading),
            value = stringResource(R.string.forge_work_locks_count_short, diffs.size),
            expandedState = expanded,
            showTopDivider = true,
            onClick = { expanded = !expanded },
        )
        if (expanded) {
            SelectionContainer {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp, bottom = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    diffs.forEach { entry ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = entry.title,
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontSize = 14.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = colors.onSurface,
                            )
                            if (!entry.before.isNullOrBlank()) {
                                Text(
                                    text = stringResource(R.string.forge_work_diff_before),
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                                    color = colors.onSurfaceVariant,
                                )
                                Text(
                                    text = entry.before,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontSize = 14.sp,
                                        lineHeight = 21.sp,
                                    ),
                                    color = colors.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = stringResource(R.string.forge_work_diff_after),
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                                color = colors.primary,
                            )
                            Text(
                                text = entry.after,
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontSize = 14.5.sp,
                                    lineHeight = 23.sp,
                                ),
                                color = colors.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ForgeTemperTrialCompareSection(
    tasks: List<DistillTrialTask>,
    writeSteps: List<ForgeStep>,
    anchorSeq: Long,
    hasRetestAnchor: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    var fullTextExpanded by remember(anchorSeq) { mutableStateOf(false) }

    val pairs = remember(tasks, writeSteps, anchorSeq) {
        tasks.mapIndexedNotNull { idx, task ->
            val taskWrites = writeSteps.filter { it.taskId == task.id }
            val beforeStep = taskWrites.lastOrNull { it.seq <= anchorSeq }
            val afterStep = taskWrites.lastOrNull { it.seq > anchorSeq }
            if (beforeStep == null && afterStep == null) null
            else Triple(task.title.ifBlank { "#${idx + 1}" }, beforeStep, afterStep)
        }
    }
    if (pairs.isEmpty()) return

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ForgeInputGroupHeader(
            title = stringResource(
                if (hasRetestAnchor) R.string.forge_work_temper_compare_heading
                else R.string.forge_work_temper_written_heading,
            ),
            actionLabel = stringResource(
                if (fullTextExpanded) R.string.forge_work_collapse
                else R.string.forge_work_temper_full_text,
            ),
            onAction = { fullTextExpanded = !fullTextExpanded },
        )

        pairs.forEachIndexed { idx, (taskTitle, beforeStep, afterStep) ->
            if (idx > 0) {
                HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.8f))
            }
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = taskTitle,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = colors.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    if (hasRetestAnchor && afterStep == null) {
                        Text(
                            text = stringResource(R.string.forge_work_temper_not_retested),
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                            color = colors.onSurfaceVariant,
                        )
                    }
                }

                if (beforeStep != null) {
                    ForgeTemperProseExcerpt(
                        label = if (hasRetestAnchor) stringResource(R.string.forge_work_temper_before_label) else null,
                        step = beforeStep,
                        highlightPrimary = false,
                        fullText = fullTextExpanded,
                    )
                }
                if (afterStep != null) {
                    ForgeTemperProseExcerpt(
                        label = stringResource(R.string.forge_work_temper_after_label),
                        step = afterStep,
                        highlightPrimary = true,
                        fullText = fullTextExpanded,
                    )
                }
            }
        }
    }
}

@Composable
private fun ForgeTemperProseExcerpt(
    label: String?,
    step: ForgeStep,
    highlightPrimary: Boolean,
    fullText: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (!label.isNullOrBlank()) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = if (highlightPrimary) colors.primary else colors.onSurfaceVariant,
            )
        }
        if (step.isFailedOrStoppedOrUnconfirmed()) {
            ForgeReviewErrorBanner(step = step)
        }
        val body = step.output?.text.orEmpty()
        if (body.isNotBlank()) {
            SelectionContainer {
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontSize = 16.sp,
                        lineHeight = 27.sp,
                        fontFamily = FontFamily.Serif,
                    ),
                    color = if (highlightPrimary) colors.primary else colors.onSurface,
                    maxLines = if (fullText) Int.MAX_VALUE else 5,
                    overflow = if (fullText) TextOverflow.Clip else TextOverflow.Ellipsis,
                )
            }
        }
        ForgeReviewStepWarnings(step = step)
    }
}

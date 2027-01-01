package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.ForgeAssessment
import me.rerere.rikkihub.data.distill.ForgeChoice
import me.rerere.rikkihub.data.distill.ForgeCommand
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgeFreshness
import me.rerere.rikkihub.data.distill.ForgeItem
import me.rerere.rikkihub.data.distill.ForgeStep
import me.rerere.rikkihub.data.distill.assessOutput
import me.rerere.rikkihub.data.distill.hasFeedback

internal data class ForgeMissingTarget(
    val sectionId: String,
    val itemId: String? = null,
)

internal data class ForgeAction(
    val label: String,
    val verb: String,
    val command: ForgeCommand = forgeCmd(),
    val missingTarget: ForgeMissingTarget? = null,
    val hint: String? = null,
)

internal sealed interface ForgeBarState {
    data class Ready(val count: Int?, val reusable: Int = 0) : ForgeBarState
    data class Missing(val target: ForgeMissingTarget, val hint: String) : ForgeBarState
    data class Running(val runId: String, val total: Int, val stepId: String?) : ForgeBarState
}

internal data class ForgeActions(
    val primary: ForgeAction,
    val secondary: List<ForgeAction> = emptyList(),
    val status: ForgeBarState,
    val previews: List<ForgeAction> = emptyList(),
)

internal data class ForgeEmbeddedPage(
    val content: @Composable () -> Unit,
    val bottomBar: @Composable () -> Unit,
)

internal fun ForgeStep.effectiveAssessment(): ForgeAssessment =
    assessment ?: assessOutput(this)

internal fun isBlendChoiceDecided(choice: ForgeChoice): Boolean = when (choice.choice) {
    "keep_primary", "adopt", "skip" -> true
    "custom" -> choice.comment.isNotBlank()
    else -> false
}

internal fun ForgeFreshness.reasonLabelRes(): Int = when (reason) {
    "source" -> R.string.forge_shell_freshness_source
    "content" -> R.string.forge_shell_freshness_content
    "range" -> R.string.forge_shell_freshness_range
    "lock" -> R.string.forge_shell_freshness_lock
    "template" -> R.string.forge_shell_freshness_template
    "direction" -> R.string.forge_shell_freshness_direction
    "task" -> R.string.forge_shell_freshness_task
    "identity" -> R.string.forge_shell_freshness_identity
    "analysis" -> R.string.forge_shell_freshness_analysis
    else -> R.string.forge_shell_bar_stale_analysis
}

private val RESULT_PRODUCING_KINDS = setOf("compose", "revise", "revise_and_retest", "apply", "edit")

internal fun List<ForgeStep>.resolveRawOnlyResult(
    draft: ForgeDraft,
    hydrationStates: Map<String, HydrationState> = emptyMap(),
): ForgeStep? {
    val explicitId = draft.resultId
    if (explicitId != null) {
        val explicitStep = lastOrNull { it.id == explicitId }
        if (explicitStep != null && hydrationStates.isStepIncomplete(explicitStep)) return null
    }
    val candidates = filter { step ->
        step.status in setOf("done", "partial") &&
            step.kind in RESULT_PRODUCING_KINDS &&
            step.output != null &&
            !step.effectiveAssessment().canSave &&
            step.output!!.text.isNotBlank()
    }
    val selected = explicitId?.let { id -> candidates.lastOrNull { it.id == id } }
    if (selected != null) return selected
    val latestLoaded = candidates.lastOrNull()
    val latestSeq = latestLoaded?.seq ?: -1L
    val hasNewerIncomplete = any { step ->
        step.kind in RESULT_PRODUCING_KINDS &&
            step.status in setOf("done", "partial") &&
            step.seq > latestSeq &&
            hydrationStates.isStepIncomplete(step)
    }
    if (hasNewerIncomplete) return null
    return latestLoaded
}

private fun hasAnyValidStyleSource(draft: ForgeDraft, inputWork: WorkCopy): Boolean =
    draft.sources.anyIndexed { index, src ->
        src.kind == "style" && src.styleId.isNotBlank() && index !in inputWork.emptySourceIndexes
    }

private inline fun <T> List<T>.anyIndexed(predicate: (Int, T) -> Boolean): Boolean {
    for (i in indices) {
        if (predicate(i, this[i])) return true
    }
    return false
}

private fun firstEmptySourceTarget(inputWork: WorkCopy): ForgeMissingTarget? =
    inputWork.emptySourceIndexes.minOrNull()?.let { ForgeMissingTarget("sources", it.toString()) }

/** A newer analysis or exploration reopens the working stage. The older draft stays readable below it. */
internal fun List<ForgeStep>.isResultStage(result: ForgeStep?, stageSeq: Long): Boolean {
    if (result == null) return false
    return maxOf(result.seq, resultStyleSteps().maxOfOrNull { it.seq } ?: -1L) >= stageSeq
}

/** Items that still block composing: open major decisions, and "write my own" left empty. */
internal fun undecidedBlendItems(analysis: ForgeStep, draft: ForgeDraft): List<ForgeItem> {
    val choices = draft.choices.filter { it.stepId == analysis.id }.associateBy { it.id }
    return analysis.output?.items.orEmpty().filter { item ->
        val choice = choices[item.id]
        when {
            choice == null -> item.kind == "major"
            else -> !isBlendChoiceDecided(choice) && (item.kind == "major" || choice.choice == "custom")
        }
    }
}

/**
 * Judges the draft the newest finished trial was written with, which may be an older version.
 * Null when the current draft is newer than every trial, so it has to be tried out first.
 */
private fun temperDiagnoseCommand(draft: ForgeDraft, steps: List<ForgeStep>): ForgeCommand? {
    val trial = steps
        .filter { it.kind == "write" && it.status == "done" && it.output?.text?.isNotBlank() == true }
        .maxByOrNull { it.seq } ?: return null
    val current = draft.resultId?.let { id -> steps.firstOrNull { it.id == id } }
    if (current != null && trial.parentId != current.id && trial.seq < current.seq) return null
    return forgeCmd(action = "diagnose", stepId = trial.parentId)
}

/** What "analyze again" has to send for the draft and trials at hand. */
internal fun reanalyzeCommand(method: String, draft: ForgeDraft, steps: List<ForgeStep>): ForgeCommand =
    if (method == "temper") {
        temperDiagnoseCommand(draft, steps) ?: forgeCmd(action = "write", taskIds = draft.tasks.map { it.id })
    } else {
        forgeCmd(action = "analyze_blend")
    }

@Composable
internal fun reanalyzeLabel(command: ForgeCommand): String = stringResource(
    when (command.action) {
        "analyze_blend" -> R.string.forge_shell_act_blend_reanalyze
        "write" -> R.string.forge_shell_act_temper_write
        else -> R.string.forge_shell_act_temper_rediagnose
    },
)

private data class ForgeMissing(val target: ForgeMissingTarget, val hint: String)

/** What the service would reject if the current draft were made again from the input as it is now. */
@Composable
private fun missingForRegeneration(
    method: String,
    draft: ForgeDraft,
    steps: List<ForgeStep>,
    command: ForgeCommand,
    inputWork: WorkCopy,
): ForgeMissing? {
    if (method == "heart") {
        val ready = draft.intent.isNotBlank() || draft.direction.isNotBlank() || draft.choices.any { it.choice == "like" }
        return if (ready) null
        else ForgeMissing(ForgeMissingTarget("intent"), stringResource(R.string.forge_shell_hint_heart_intent))
    }
    firstEmptySourceTarget(inputWork)?.let {
        return ForgeMissing(it, stringResource(R.string.forge_shell_hint_empty_source_blocks))
    }
    val sources = ForgeMissingTarget("sources")
    if (method == "blend") {
        if (draft.sources.firstOrNull()?.kind != "style") {
            return ForgeMissing(sources, stringResource(R.string.forge_shell_hint_blend_primary))
        }
        if (draft.sources.size < 2) return ForgeMissing(sources, stringResource(R.string.forge_shell_hint_blend_two))
        val undecided = steps.firstOrNull { it.id == command.stepId }?.let { undecidedBlendItems(it, draft) }.orEmpty()
        return undecided.firstOrNull()?.let {
            ForgeMissing(
                ForgeMissingTarget("decision", it.id),
                stringResource(R.string.forge_shell_hint_blend_decisions, undecided.size),
            )
        }
    }
    if (command.action == "write" && draft.tasks.isEmpty()) {
        return ForgeMissing(ForgeMissingTarget("tasks"), stringResource(R.string.forge_shell_hint_pick_tasks))
    }
    // Feedback and temper can keep working on their own result after the source style is gone.
    if (method !in setOf("feedback", "temper") && !hasAnyValidStyleSource(draft, inputWork)) {
        return ForgeMissing(sources, stringResource(R.string.forge_shell_hint_pick_style))
    }
    if (method == "branch" && !hasBranchDirection(draft, inputWork)) {
        return ForgeMissing(ForgeMissingTarget("direction"), stringResource(R.string.forge_shell_hint_branch_direction))
    }
    if (method == "feedback" && !draft.hasFeedback()) {
        return ForgeMissing(ForgeMissingTarget("feedback"), stringResource(R.string.forge_shell_hint_feedback_input))
    }
    return null
}

private fun hasBranchDirection(draft: ForgeDraft, inputWork: WorkCopy): Boolean =
    draft.direction.isNotBlank() ||
        (draft.intent.isNotBlank() && inputWork.pendingComment != BRANCH_DIRECTION_CLEARED_SENTINEL)

private fun regenerateCommandForResult(
    method: String,
    draft: ForgeDraft,
    steps: List<ForgeStep>,
    resultStep: ForgeStep,
    record: ForgeRecordCopy?,
): ForgeCommand {
    val originKind = when (resultStep.kind) {
        "apply", "edit" -> steps.lastOrNull {
            it.seq < resultStep.seq && it.kind in setOf("compose", "revise", "revise_and_retest")
        }?.kind ?: defaultGenerationAction(method)
        else -> resultStep.kind
    }
    return when (method) {
        "heart" -> forgeCmd(action = "compose")
        "blend" -> {
            val analysis = steps.resolveActiveAnalysis(draft, setOf("analyze_blend"))
            if (analysis != null && analysis.effectiveAssessment().canUseAnalysis) {
                forgeCmd(action = "compose", stepId = analysis.id)
            } else {
                forgeCmd(action = "analyze_blend")
            }
        }
        "temper" -> {
            val diag = steps.resolveActiveAnalysis(draft, setOf("diagnose"))
            if (diag != null && diag.effectiveAssessment().canUseAnalysis) {
                val diagWork = record?.workFor(diag.id) ?: WorkCopy()
                val usable = diag.effectiveAssessment().usableItemIds.toSet()
                val approved = diagWork.approvedIds.filter { it in usable }
                val retest = (diagWork.retestTaskIds ?: draft.tasks.map { it.id }.toSet())
                    .filter { id -> draft.tasks.any { it.id == id } }
                if (approved.isNotEmpty() || retest.isNotEmpty()) {
                    forgeCmd(
                        action = "revise_and_retest",
                        stepId = diag.id,
                        itemIds = approved,
                        taskIds = retest,
                    )
                } else {
                    reanalyzeCommand(method, draft, steps)
                }
            } else if (draft.tasks.isNotEmpty()) {
                reanalyzeCommand(method, draft, steps)
            } else {
                forgeCmd(action = "generate_tasks")
            }
        }
        else -> forgeCmd(action = originKind.ifBlank { defaultGenerationAction(method) })
    }
}

private fun defaultGenerationAction(method: String): String = when (method) {
    "heart", "blend" -> "compose"
    "extract" -> "find_evidence"
    "compare" -> "compare"
    "temper" -> "revise_and_retest"
    else -> "revise"
}

/** Any change to text, picks or layout clears [WorkCopy.savedStyleId], so its presence means "still as saved". */
private fun WorkCopy.isSavedAsShown(): Boolean = !savedStyleId.isNullOrBlank() && conflictBlockIds.isEmpty()

@Composable
private fun saveOrUseAction(resultStep: ForgeStep, resultWork: WorkCopy): ForgeAction {
    if (resultWork.isSavedAsShown()) {
        return ForgeAction(
            label = stringResource(R.string.forge_shell_act_use_assistant),
            verb = "assistant",
            command = forgeCmd(stepId = resultStep.id, targetId = resultWork.savedStyleId),
        )
    }
    val conflictBlockId = resultWork.conflictBlockIds.firstOrNull()
    return ForgeAction(
        label = stringResource(R.string.forge_shell_act_save_library),
        verb = "save-visible",
        command = forgeCmd(stepId = resultStep.id, name = resultWork.saveName.orEmpty()),
        missingTarget = conflictBlockId?.let { ForgeMissingTarget("result", it) },
        hint = conflictBlockId?.let { stringResource(R.string.forge_shell_hint_resolve_edit_conflict) },
    )
}

/** Keeps an older draft savable while a newer analysis is being worked on. */
@Composable
private fun olderResultActions(buffer: ForgeMethodBuffer, result: ForgeStep?): List<ForgeAction> {
    if (result == null) return emptyList()
    return listOf(saveOrUseAction(result, buffer.record?.workFor(result.id) ?: WorkCopy()))
}

@Composable
private fun buildResultTrialActions(
    method: String,
    draft: ForgeDraft,
    resultStep: ForgeStep,
    resultWork: WorkCopy,
): ForgeActions {
    val writeLabel = stringResource(R.string.forge_shell_act_trial_write)
    val origLabel = stringResource(R.string.forge_shell_act_trial_original)
    if (draft.tasks.isEmpty()) {
        val target = ForgeMissingTarget("tasks")
        val hint = stringResource(R.string.forge_shell_hint_pick_tasks)
        val primary = ForgeAction(
            label = writeLabel,
            verb = "runs",
            command = forgeCmd(action = "write", stepId = resultStep.id),
            missingTarget = target,
            hint = hint,
        )
        return ForgeActions(
            primary = primary,
            status = ForgeBarState.Missing(target, hint),
        )
    }
    val taskIds = resultWork.retestTaskIds
        ?.filter { id -> draft.tasks.any { it.id == id } }
        ?.takeIf { it.isNotEmpty() }
        ?: draft.tasks.map { it.id }
    val primary = ForgeAction(
        label = writeLabel,
        verb = "runs",
        command = forgeCmd(action = "write", stepId = resultStep.id, taskIds = taskIds),
    )
    val secondary = if (resultStep.original != null || method != "heart") {
        listOf(
            ForgeAction(
                label = origLabel,
                verb = "runs",
                command = forgeCmd(action = "write_original", stepId = resultStep.id, taskIds = taskIds),
            ),
        )
    } else {
        emptyList()
    }
    return ForgeActions(
        primary = primary,
        secondary = secondary,
        status = ForgeBarState.Ready(count = taskIds.size),
        previews = listOf(primary) + secondary,
    )
}

@Composable
private fun buildResultActions(
    method: String,
    buffer: ForgeMethodBuffer,
    resultStep: ForgeStep,
    resultWork: WorkCopy,
    inputWork: WorkCopy,
    rawOnly: Boolean = false,
): ForgeActions {
    val draft = buffer.localDraft
    val steps = buffer.shownSteps

    if (!rawOnly && resultWork.activeTab == 2) {
        return buildResultTrialActions(method, draft, resultStep, resultWork)
    }

    val freshness = buffer.freshness
    val staleAnalysis = freshness != null && !freshness.fresh && (method == "blend" || method == "temper")
    val regenCmd = if (staleAnalysis) {
        reanalyzeCommand(method, draft, steps)
    } else {
        regenerateCommandForResult(method, draft, steps, resultStep, buffer.record)
    }
    val regenLabel = when {
        staleAnalysis || regenCmd.action in setOf("analyze_blend", "diagnose", "write") -> reanalyzeLabel(regenCmd)
        regenCmd.action == "generate_tasks" -> stringResource(R.string.forge_shell_act_temper_gen_tasks)
        else -> stringResource(R.string.forge_shell_act_refine_again)
    }
    val regenMissing = missingForRegeneration(method, draft, steps, regenCmd, inputWork)
    val regenAction = ForgeAction(
        label = regenLabel,
        verb = "runs",
        command = regenCmd,
        missingTarget = regenMissing?.target,
        hint = regenMissing?.hint,
    )

    if (rawOnly) {
        val primary = ForgeAction(
            label = stringResource(R.string.forge_shell_act_save_raw_copy),
            verb = "copy-draft",
            command = forgeCmd(stepId = resultStep.id, name = resultWork.saveName.orEmpty()),
        )
        return ForgeActions(
            primary = primary,
            secondary = listOf(regenAction),
            status = ForgeBarState.Ready(count = 0),
            previews = if (regenAction.missingTarget == null) listOf(regenAction) else emptyList(),
        )
    }

    val saveAction = saveOrUseAction(resultStep, resultWork)
    val status = if (saveAction.missingTarget != null && saveAction.hint != null) {
        ForgeBarState.Missing(saveAction.missingTarget, saveAction.hint)
    } else {
        ForgeBarState.Ready(count = 0)
    }
    return ForgeActions(
        primary = saveAction,
        secondary = listOf(regenAction),
        status = status,
        previews = if (regenAction.missingTarget == null) listOf(regenAction) else emptyList(),
    )
}

@Composable
internal fun resolveForgeActions(
    method: String,
    buffer: ForgeMethodBuffer,
    work: WorkCopy,
): ForgeActions {
    if (buffer.hasActiveRun) {
        val allSteps = buffer.mergedSteps
        val runningStep = allSteps.lastOrNull { it.status == "running" }
            ?: allSteps.lastOrNull { it.status == "stopping" }
            ?: allSteps.lastOrNull { it.isActiveStatus() }
        val runId = buffer.activeRunId ?: runningStep?.runId.orEmpty()
        val runSteps = allSteps.filter { it.runId == runId }
        val latestUnitCount = runSteps.groupBy { it.unitKey }.size.coerceAtLeast(1)
        return ForgeActions(
            primary = ForgeAction(
                label = stringResource(R.string.forge_shell_run_stop),
                verb = "stop",
                command = forgeCmd(),
            ),
            secondary = emptyList(),
            status = ForgeBarState.Running(
                runId = runId,
                total = latestUnitCount,
                stepId = runningStep?.id,
            ),
            previews = emptyList(),
        )
    }

    val draft = buffer.localDraft
    val inputWork = buffer.record?.workFor(null) ?: work
    val steps = buffer.shownSteps
    val hydrationStates = buffer.hydrationStates
    val activeResult = steps.resolveActiveResult(draft, hydrationStates)
    val rawOnlyResult = if (activeResult == null) steps.resolveRawOnlyResult(draft, hydrationStates) else null

    return when (method) {
        "heart" -> resolveHeartActions(buffer, draft, steps, activeResult, rawOnlyResult, work, inputWork)
        "extract" -> resolveExtractActions(buffer, draft, inputWork)
        "blend" -> resolveBlendActions(buffer, draft, steps, activeResult, rawOnlyResult, work, inputWork)
        "condense" -> resolveCondenseOrGeneralizeActions("condense", buffer, draft, activeResult, rawOnlyResult, work, inputWork)
        "generalize" -> resolveCondenseOrGeneralizeActions("generalize", buffer, draft, activeResult, rawOnlyResult, work, inputWork)
        "branch" -> resolveBranchActions(buffer, draft, activeResult, rawOnlyResult, work, inputWork)
        "feedback" -> resolveFeedbackActions(buffer, draft, steps, activeResult, rawOnlyResult, work, inputWork)
        "compare" -> resolveCompareActions(buffer, draft, steps, work, inputWork)
        "temper" -> resolveTemperActions(buffer, draft, steps, activeResult, rawOnlyResult, work, inputWork)
        else -> resolveHeartActions(buffer, draft, steps, activeResult, rawOnlyResult, work, inputWork)
    }
}

@Composable
private fun resolveHeartActions(
    buffer: ForgeMethodBuffer,
    draft: ForgeDraft,
    steps: List<ForgeStep>,
    activeResult: ForgeStep?,
    rawOnlyResult: ForgeStep?,
    work: WorkCopy,
    inputWork: WorkCopy,
): ForgeActions {
    val exploreSteps = steps.filter {
        it.kind == "explore" && it.status in setOf("done", "partial") && it.output?.pieces.orEmpty().isNotEmpty()
    }
    val latestExploreSeq = exploreSteps.maxOfOrNull { it.seq } ?: -1L
    if (activeResult != null && steps.isResultStage(activeResult, latestExploreSeq)) {
        val resultWork = buffer.record?.workFor(activeResult.id) ?: work
        return buildResultActions("heart", buffer, activeResult, resultWork, inputWork)
    }
    if (rawOnlyResult != null && rawOnlyResult.seq >= latestExploreSeq) {
        val resultWork = buffer.record?.workFor(rawOnlyResult.id) ?: work
        return buildResultActions("heart", buffer, rawOnlyResult, resultWork, inputWork, rawOnly = true)
    }

    val likedCount = draft.choices
        .filter { it.choice == "like" }
        .map { it.stepId to it.id }
        .toSet()
        .size
    val hasIntentOrDir = draft.intent.isNotBlank() || draft.direction.isNotBlank()
    val canCompose = hasIntentOrDir || likedCount > 0
    val canExplore = hasIntentOrDir
    val hasPieces = exploreSteps.isNotEmpty()
    val missingTarget = ForgeMissingTarget("intent")
    val missingHint = stringResource(R.string.forge_shell_hint_heart_intent)

    val composeLabel = if (hasPieces && likedCount > 0) {
        stringResource(R.string.forge_shell_act_heart_compose_picks, likedCount)
    } else {
        stringResource(R.string.forge_shell_act_heart_compose)
    }
    val exploreLabel = if (hasPieces) {
        stringResource(R.string.forge_shell_act_heart_try_again)
    } else {
        stringResource(R.string.forge_shell_act_heart_try)
    }

    val composeAction = ForgeAction(
        label = composeLabel,
        verb = "runs",
        command = forgeCmd(action = "compose"),
        missingTarget = if (canCompose) null else missingTarget,
        hint = if (canCompose) null else missingHint,
    )
    val exploreAction = ForgeAction(
        label = exploreLabel,
        verb = "runs",
        command = forgeCmd(action = "explore"),
        missingTarget = if (canExplore) null else missingTarget,
        hint = if (canExplore) null else missingHint,
    )
    val previews = buildList {
        if (canCompose) add(composeAction)
        if (canExplore) add(exploreAction)
    }
    return ForgeActions(
        primary = composeAction,
        secondary = listOf(exploreAction) + olderResultActions(buffer, activeResult),
        status = if (canCompose) ForgeBarState.Ready(count = 1) else ForgeBarState.Missing(missingTarget, missingHint),
        previews = previews,
    )
}

@Composable
private fun resolveExtractActions(
    buffer: ForgeMethodBuffer,
    draft: ForgeDraft,
    inputWork: WorkCopy,
): ForgeActions {
    val segment = buffer.record?.segment?.ifBlank { "source" } ?: "source"
    val switchToSource = ForgeAction(
        label = stringResource(R.string.forge_shell_act_extract_source),
        verb = "source",
        command = forgeCmd(),
    )
    if (segment != "evidence") {
        return ForgeActions(
            primary = switchToSource,
            status = ForgeBarState.Ready(count = null),
        )
    }

    val emptyTarget = firstEmptySourceTarget(inputWork)
    val hasStyle = hasAnyValidStyleSource(draft, inputWork)
    val hasEvidenceMaterial = draft.sources.any { src ->
        (src.kind == "style" && src.styleId.isNotBlank()) ||
            !src.materialId.isNullOrBlank() ||
            !src.jobId.isNullOrBlank() ||
            (src.kind in setOf("prose", "text") && src.text.isNotBlank())
    }
    val canFind = emptyTarget == null && hasStyle && hasEvidenceMaterial
    val target = emptyTarget ?: ForgeMissingTarget("sources")
    val hint = if (emptyTarget != null) {
        stringResource(R.string.forge_shell_hint_empty_source_blocks)
    } else {
        stringResource(R.string.forge_shell_hint_extract_evidence)
    }
    val primary = ForgeAction(
        label = stringResource(R.string.forge_shell_act_find_evidence),
        verb = "runs",
        command = forgeCmd(action = "find_evidence"),
        missingTarget = if (canFind) null else target,
        hint = if (canFind) null else hint,
    )
    return ForgeActions(
        primary = primary,
        secondary = listOf(switchToSource),
        status = if (canFind) ForgeBarState.Ready(count = 1) else ForgeBarState.Missing(target, hint),
        previews = if (canFind) listOf(primary) else emptyList(),
    )
}

@Composable
private fun resolveBlendActions(
    buffer: ForgeMethodBuffer,
    draft: ForgeDraft,
    steps: List<ForgeStep>,
    activeResult: ForgeStep?,
    rawOnlyResult: ForgeStep?,
    work: WorkCopy,
    inputWork: WorkCopy,
): ForgeActions {
    val segment = buffer.record?.segment?.ifBlank { "primary" } ?: "primary"
    if (segment == "ratio") {
        return ForgeActions(
            primary = ForgeAction(
                label = stringResource(R.string.forge_shell_act_blend_primary),
                verb = "primary",
                command = forgeCmd(),
            ),
            status = ForgeBarState.Ready(count = null),
        )
    }

    val activeAnalysis = steps.resolveActiveAnalysis(draft, setOf("analyze_blend"), buffer.hydrationStates)
    val analysisSeq = activeAnalysis?.seq ?: -1L
    if (activeResult != null && steps.isResultStage(activeResult, analysisSeq)) {
        val resultWork = buffer.record?.workFor(activeResult.id) ?: work
        return buildResultActions("blend", buffer, activeResult, resultWork, inputWork)
    }
    if (rawOnlyResult != null && rawOnlyResult.seq >= analysisSeq) {
        val resultWork = buffer.record?.workFor(rawOnlyResult.id) ?: work
        return buildResultActions("blend", buffer, rawOnlyResult, resultWork, inputWork, rawOnly = true)
    }

    val emptyTarget = firstEmptySourceTarget(inputWork)
    val first = draft.sources.firstOrNull()
    val firstIsStyle = first != null && first.kind == "style" && first.styleId.isNotBlank() && 0 !in inputWork.emptySourceIndexes
    val hasTwoSources = draft.sources.size >= 2

    if (emptyTarget != null || !firstIsStyle || !hasTwoSources) {
        val target = emptyTarget ?: ForgeMissingTarget("sources")
        val hint = when {
            emptyTarget != null -> stringResource(R.string.forge_shell_hint_empty_source_blocks)
            !firstIsStyle -> stringResource(R.string.forge_shell_hint_blend_primary)
            else -> stringResource(R.string.forge_shell_hint_blend_two)
        }
        val primary = ForgeAction(
            label = stringResource(R.string.forge_shell_act_blend_analyze),
            verb = "runs",
            command = forgeCmd(action = "analyze_blend"),
            missingTarget = target,
            hint = hint,
        )
        return ForgeActions(
            primary = primary,
            status = ForgeBarState.Missing(target, hint),
        )
    }

    val proseCount = draft.sources.count { it.kind == "prose" }
    val analyzeEst = if (proseCount > 0) proseCount + 1 else 1
    val analysisValid = activeAnalysis != null && activeAnalysis.effectiveAssessment().canUseAnalysis
    if (!analysisValid) {
        val primary = ForgeAction(
            label = stringResource(R.string.forge_shell_act_blend_analyze),
            verb = "runs",
            command = forgeCmd(action = "analyze_blend"),
        )
        return ForgeActions(
            primary = primary,
            status = ForgeBarState.Ready(count = analyzeEst),
            previews = listOf(primary),
        )
    }

    val freshness = buffer.freshness
    if (freshness != null && !freshness.fresh) {
        val primary = ForgeAction(
            label = stringResource(R.string.forge_shell_act_blend_reanalyze),
            verb = "runs",
            command = forgeCmd(action = "analyze_blend"),
        )
        return ForgeActions(
            primary = primary,
            secondary = olderResultActions(buffer, activeResult),
            status = ForgeBarState.Ready(count = analyzeEst),
            previews = listOf(primary),
        )
    }

    val unresolved = undecidedBlendItems(activeAnalysis, draft)
    val olderResult = olderResultActions(buffer, activeResult)
    val recompareAction = ForgeAction(
        label = stringResource(R.string.forge_shell_act_blend_recompare),
        verb = "runs",
        command = forgeCmd(action = "analyze_blend"),
    )
    if (unresolved.isNotEmpty()) {
        val target = ForgeMissingTarget("decision", unresolved.first().id)
        val hint = stringResource(R.string.forge_shell_hint_blend_decisions, unresolved.size)
        val composeDimmed = ForgeAction(
            label = stringResource(R.string.forge_shell_act_blend_compose),
            verb = "runs",
            command = forgeCmd(action = "compose", stepId = activeAnalysis.id),
            missingTarget = target,
            hint = hint,
        )
        return ForgeActions(
            primary = composeDimmed,
            secondary = listOf(recompareAction) + olderResult,
            status = ForgeBarState.Missing(target, hint),
            previews = listOf(recompareAction),
        )
    }

    val composeAction = ForgeAction(
        label = stringResource(R.string.forge_shell_act_blend_compose),
        verb = "runs",
        command = forgeCmd(action = "compose", stepId = activeAnalysis.id),
    )
    return ForgeActions(
        primary = composeAction,
        secondary = listOf(recompareAction) + olderResult,
        status = ForgeBarState.Ready(count = 1),
        previews = listOf(composeAction, recompareAction),
    )
}

@Composable
private fun resolveCondenseOrGeneralizeActions(
    method: String,
    buffer: ForgeMethodBuffer,
    draft: ForgeDraft,
    activeResult: ForgeStep?,
    rawOnlyResult: ForgeStep?,
    work: WorkCopy,
    inputWork: WorkCopy,
): ForgeActions {
    if (activeResult != null) {
        val resultWork = buffer.record?.workFor(activeResult.id) ?: work
        return buildResultActions(method, buffer, activeResult, resultWork, inputWork)
    }
    if (rawOnlyResult != null) {
        val resultWork = buffer.record?.workFor(rawOnlyResult.id) ?: work
        return buildResultActions(method, buffer, rawOnlyResult, resultWork, inputWork, rawOnly = true)
    }

    val label = stringResource(
        if (method == "condense") R.string.forge_shell_act_condense_run
        else R.string.forge_shell_act_generalize_run,
    )
    val emptyTarget = firstEmptySourceTarget(inputWork)
    val hasMother = hasAnyValidStyleSource(draft, inputWork)
    if (emptyTarget != null || !hasMother) {
        val target = emptyTarget ?: ForgeMissingTarget("sources")
        val hint = if (emptyTarget != null) {
            stringResource(R.string.forge_shell_hint_empty_source_blocks)
        } else {
            stringResource(R.string.forge_shell_hint_pick_style)
        }
        val primary = ForgeAction(
            label = label,
            verb = "runs",
            command = forgeCmd(action = "revise"),
            missingTarget = target,
            hint = hint,
        )
        return ForgeActions(primary = primary, status = ForgeBarState.Missing(target, hint))
    }

    val primary = ForgeAction(label = label, verb = "runs", command = forgeCmd(action = "revise"))
    return ForgeActions(
        primary = primary,
        status = ForgeBarState.Ready(count = 1),
        previews = listOf(primary),
    )
}

@Composable
private fun resolveBranchActions(
    buffer: ForgeMethodBuffer,
    draft: ForgeDraft,
    activeResult: ForgeStep?,
    rawOnlyResult: ForgeStep?,
    work: WorkCopy,
    inputWork: WorkCopy,
): ForgeActions {
    if (activeResult != null) {
        val resultWork = buffer.record?.workFor(activeResult.id) ?: work
        return buildResultActions("branch", buffer, activeResult, resultWork, inputWork)
    }
    if (rawOnlyResult != null) {
        val resultWork = buffer.record?.workFor(rawOnlyResult.id) ?: work
        return buildResultActions("branch", buffer, rawOnlyResult, resultWork, inputWork, rawOnly = true)
    }

    val label = stringResource(R.string.forge_shell_act_branch_run)
    val emptyTarget = firstEmptySourceTarget(inputWork)
    val hasMother = hasAnyValidStyleSource(draft, inputWork)
    if (emptyTarget != null || !hasMother) {
        val target = emptyTarget ?: ForgeMissingTarget("sources")
        val hint = if (emptyTarget != null) {
            stringResource(R.string.forge_shell_hint_empty_source_blocks)
        } else {
            stringResource(R.string.forge_shell_hint_pick_style)
        }
        val primary = ForgeAction(
            label = label,
            verb = "runs",
            command = forgeCmd(action = "revise"),
            missingTarget = target,
            hint = hint,
        )
        return ForgeActions(primary = primary, status = ForgeBarState.Missing(target, hint))
    }

    if (!hasBranchDirection(draft, inputWork)) {
        val target = ForgeMissingTarget("direction")
        val hint = stringResource(R.string.forge_shell_hint_branch_direction)
        val primary = ForgeAction(
            label = label,
            verb = "runs",
            command = forgeCmd(action = "revise"),
            missingTarget = target,
            hint = hint,
        )
        return ForgeActions(primary = primary, status = ForgeBarState.Missing(target, hint))
    }

    val primary = ForgeAction(label = label, verb = "runs", command = forgeCmd(action = "revise"))
    return ForgeActions(
        primary = primary,
        status = ForgeBarState.Ready(count = 1),
        previews = listOf(primary),
    )
}

@Composable
private fun resolveFeedbackActions(
    buffer: ForgeMethodBuffer,
    draft: ForgeDraft,
    steps: List<ForgeStep>,
    activeResult: ForgeStep?,
    rawOnlyResult: ForgeStep?,
    work: WorkCopy,
    inputWork: WorkCopy,
): ForgeActions {
    if (activeResult != null) {
        val resultWork = buffer.record?.workFor(activeResult.id) ?: work
        return buildResultActions("feedback", buffer, activeResult, resultWork, inputWork)
    }
    if (rawOnlyResult != null) {
        val resultWork = buffer.record?.workFor(rawOnlyResult.id) ?: work
        return buildResultActions("feedback", buffer, rawOnlyResult, resultWork, inputWork, rawOnly = true)
    }

    val emptyTarget = firstEmptySourceTarget(inputWork)
    val hasStyle = hasAnyValidStyleSource(draft, inputWork)
    val hasProse = draft.sources.any { it.kind == "prose" && it.text.isNotBlank() } ||
        steps.any {
            it.kind in setOf("write", "write_original", "rewrite") &&
                it.status in setOf("done", "partial") &&
                it.output?.text?.isNotBlank() == true
        }
    val hasFb = draft.hasFeedback()
    val fbCount = draft.marks.count {
        it.kind in setOf("comment", "keep", "delete") || it.comment.isNotBlank()
    } + (if (draft.feedback.isNotBlank()) 1 else 0) +
        (if (draft.direction.isNotBlank()) 1 else 0) +
        (if (draft.intent.isNotBlank()) 1 else 0) +
        draft.choices.size

    val deriveAction = ForgeAction(
        label = stringResource(R.string.forge_shell_act_derive_task),
        verb = "runs",
        command = forgeCmd(action = "derive_task"),
    )

    if (!hasStyle && hasProse && emptyTarget == null) {
        return ForgeActions(
            primary = deriveAction,
            status = ForgeBarState.Ready(count = 1),
            previews = listOf(deriveAction),
        )
    }

    val reviseLabel = if (fbCount > 0) {
        stringResource(R.string.forge_shell_act_feedback_run_count, fbCount)
    } else {
        stringResource(R.string.forge_shell_act_feedback_run)
    }

    if (emptyTarget != null || !hasStyle) {
        val target = emptyTarget ?: ForgeMissingTarget("sources")
        val hint = if (emptyTarget != null) {
            stringResource(R.string.forge_shell_hint_empty_source_blocks)
        } else {
            stringResource(R.string.forge_shell_hint_pick_style)
        }
        val primary = ForgeAction(
            label = reviseLabel,
            verb = "runs",
            command = forgeCmd(action = "revise"),
            missingTarget = target,
            hint = hint,
        )
        return ForgeActions(
            primary = primary,
            secondary = if (hasProse) listOf(deriveAction) else emptyList(),
            status = ForgeBarState.Missing(target, hint),
            previews = if (hasProse) listOf(deriveAction) else emptyList(),
        )
    }

    if (!hasFb) {
        val target = ForgeMissingTarget("feedback")
        val hint = stringResource(R.string.forge_shell_hint_feedback_input)
        val primary = ForgeAction(
            label = reviseLabel,
            verb = "runs",
            command = forgeCmd(action = "revise"),
            missingTarget = target,
            hint = hint,
        )
        return ForgeActions(
            primary = primary,
            secondary = if (hasProse) listOf(deriveAction) else emptyList(),
            status = ForgeBarState.Missing(target, hint),
            previews = if (hasProse) listOf(deriveAction) else emptyList(),
        )
    }

    val primary = ForgeAction(
        label = reviseLabel,
        verb = "runs",
        command = forgeCmd(action = "revise"),
    )
    val secondary = if (hasProse) listOf(deriveAction) else emptyList()
    return ForgeActions(
        primary = primary,
        secondary = secondary,
        status = ForgeBarState.Ready(count = 1),
        previews = listOf(primary) + secondary,
    )
}

@Composable
private fun resolveCompareActions(
    buffer: ForgeMethodBuffer,
    draft: ForgeDraft,
    steps: List<ForgeStep>,
    work: WorkCopy,
    inputWork: WorkCopy,
): ForgeActions {
    val emptyTarget = firstEmptySourceTarget(inputWork)
    val validStyles = draft.sources.filterIndexed { index, src ->
        src.kind == "style" && src.styleId.isNotBlank() && index !in inputWork.emptySourceIndexes
    }
    val hasTwoStyles = emptyTarget == null && validStyles.size >= 2
    val activeCompare = steps.resolveActiveAnalysis(draft, setOf("compare"), buffer.hydrationStates)
    val compareValid = activeCompare != null && activeCompare.effectiveAssessment().canUseAnalysis
    val onTrialTab = inputWork.activeTab == 1

    if (!hasTwoStyles) {
        val target = emptyTarget ?: ForgeMissingTarget("sources")
        val hint = if (emptyTarget != null) {
            stringResource(R.string.forge_shell_hint_empty_source_blocks)
        } else {
            stringResource(R.string.forge_shell_hint_compare_two)
        }
        val primary = ForgeAction(
            label = stringResource(
                if (onTrialTab) R.string.forge_shell_act_compare_write
                else R.string.forge_shell_act_compare_run,
            ),
            verb = "runs",
            command = forgeCmd(action = if (onTrialTab) "write" else "compare"),
            missingTarget = target,
            hint = hint,
        )
        return ForgeActions(primary = primary, status = ForgeBarState.Missing(target, hint))
    }

    val taskIds = (work.retestTaskIds?.filter { id -> draft.tasks.any { it.id == id } }?.takeIf { it.isNotEmpty() }
        ?: draft.tasks.map { it.id })
    val writeAction = ForgeAction(
        label = stringResource(R.string.forge_shell_act_compare_write),
        verb = "runs",
        command = forgeCmd(action = "write", taskIds = taskIds),
    )
    val compareAction = ForgeAction(
        label = stringResource(
            if (compareValid) R.string.forge_shell_act_compare_recompare
            else R.string.forge_shell_act_compare_run,
        ),
        verb = "runs",
        command = forgeCmd(action = "compare"),
    )

    if (onTrialTab) {
        if (taskIds.isEmpty()) {
            val target = ForgeMissingTarget("tasks")
            val hint = stringResource(R.string.forge_shell_hint_pick_tasks)
            val dimmedWrite = writeAction.copy(missingTarget = target, hint = hint)
            return ForgeActions(
                primary = dimmedWrite,
                secondary = listOf(compareAction),
                status = ForgeBarState.Missing(target, hint),
                previews = listOf(compareAction),
            )
        }
        return ForgeActions(
            primary = writeAction,
            secondary = listOf(compareAction),
            status = ForgeBarState.Ready(count = validStyles.size * taskIds.size),
            previews = listOf(writeAction, compareAction),
        )
    }

    if (compareValid && activeCompare != null) {
        val compareWork = buffer.record?.workFor(activeCompare.id) ?: work
        val usableIds = activeCompare.effectiveAssessment().usableItemIds.toSet()
        val selectedTransfer = compareWork.transferIds.filter { it in usableIds }
        if (selectedTransfer.isNotEmpty()) {
            val transferPrimary = ForgeAction(
                label = stringResource(R.string.forge_shell_act_compare_transfer, selectedTransfer.size),
                verb = "transfer",
                command = forgeCmd(
                    stepId = activeCompare.id,
                    itemIds = selectedTransfer,
                ).copy(draft = compareWork.transferPrimary?.let { ForgeDraft(sources = listOf(it)) }),
            )
            val secondary = buildList {
                add(compareAction)
                if (taskIds.isNotEmpty()) add(writeAction)
            }
            val previews = buildList {
                add(compareAction)
                if (taskIds.isNotEmpty()) add(writeAction)
            }
            return ForgeActions(
                primary = transferPrimary,
                secondary = secondary,
                status = ForgeBarState.Ready(count = 0),
                previews = previews,
            )
        }
    }

    val secondary = if (taskIds.isNotEmpty()) listOf(writeAction) else emptyList()
    return ForgeActions(
        primary = compareAction,
        secondary = secondary,
        status = ForgeBarState.Ready(count = 1),
        previews = listOf(compareAction) + secondary,
    )
}

@Composable
private fun resolveTemperActions(
    buffer: ForgeMethodBuffer,
    draft: ForgeDraft,
    steps: List<ForgeStep>,
    activeResult: ForgeStep?,
    rawOnlyResult: ForgeStep?,
    work: WorkCopy,
    inputWork: WorkCopy,
): ForgeActions {
    val activeDiagnose = steps.resolveActiveAnalysis(draft, setOf("diagnose"), buffer.hydrationStates)
    val diagnoseSeq = activeDiagnose?.seq ?: -1L
    val diagnoseCommand = temperDiagnoseCommand(draft, steps)

    if (activeResult != null && steps.isResultStage(activeResult, diagnoseSeq)) {
        val resultWork = buffer.record?.workFor(activeResult.id) ?: work
        return buildResultActions("temper", buffer, activeResult, resultWork, inputWork)
    }
    if (rawOnlyResult != null && rawOnlyResult.seq >= diagnoseSeq) {
        val resultWork = buffer.record?.workFor(rawOnlyResult.id) ?: work
        return buildResultActions("temper", buffer, rawOnlyResult, resultWork, inputWork, rawOnly = true)
    }

    val emptyTarget = firstEmptySourceTarget(inputWork)
    val hasSource = hasAnyValidStyleSource(draft, inputWork) ||
        (activeResult?.effectiveAssessment()?.canUseStyle == true)
    if (emptyTarget != null || !hasSource) {
        val target = emptyTarget ?: ForgeMissingTarget("sources")
        val hint = if (emptyTarget != null) {
            stringResource(R.string.forge_shell_hint_empty_source_blocks)
        } else {
            stringResource(R.string.forge_shell_hint_pick_style)
        }
        val primary = ForgeAction(
            label = stringResource(R.string.forge_shell_act_temper_gen_tasks),
            verb = "runs",
            command = forgeCmd(action = "generate_tasks"),
            missingTarget = target,
            hint = hint,
        )
        return ForgeActions(primary = primary, status = ForgeBarState.Missing(target, hint))
    }

    if (draft.tasks.isEmpty()) {
        val primary = ForgeAction(
            label = stringResource(R.string.forge_shell_act_temper_gen_tasks),
            verb = "runs",
            command = forgeCmd(action = "generate_tasks"),
        )
        return ForgeActions(
            primary = primary,
            status = ForgeBarState.Ready(count = 1),
            previews = listOf(primary),
        )
    }

    val genMoreAction = ForgeAction(
        label = stringResource(R.string.forge_shell_act_temper_gen_more),
        verb = "runs",
        command = forgeCmd(action = "generate_tasks"),
    )
    val selectedTaskIds = (work.retestTaskIds?.filter { id -> draft.tasks.any { it.id == id } }?.takeIf { it.isNotEmpty() }
        ?: draft.tasks.map { it.id })
    val writeAction = ForgeAction(
        label = stringResource(R.string.forge_shell_act_temper_write),
        verb = "runs",
        command = forgeCmd(action = "write", taskIds = selectedTaskIds),
    )
    val olderResult = olderResultActions(buffer, activeResult)
    // Without a trial of the current draft there is nothing to judge yet, so write it first.
    val rediagnose = if (diagnoseCommand == null) writeAction else ForgeAction(
        label = stringResource(R.string.forge_shell_act_temper_rediagnose),
        verb = "runs",
        command = diagnoseCommand,
    )

    if (activeDiagnose != null && activeDiagnose.effectiveAssessment().canUseAnalysis) {
        val freshness = buffer.freshness
        if (freshness != null && !freshness.fresh) {
            val other = listOf(writeAction) - rediagnose
            return ForgeActions(
                primary = rediagnose,
                secondary = other + genMoreAction + olderResult,
                status = ForgeBarState.Ready(count = if (diagnoseCommand == null) selectedTaskIds.size + 1 else 1),
                previews = listOf(rediagnose) + other + genMoreAction,
            )
        }

        val diagWork = buffer.record?.workFor(activeDiagnose.id) ?: work
        val usableFindings = activeDiagnose.effectiveAssessment().usableItemIds.toSet()
        val approvedIds = diagWork.approvedIds.filter { it in usableFindings }
        val retestIds = (diagWork.retestTaskIds ?: draft.tasks.map { it.id }.toSet())
            .filter { id -> draft.tasks.any { it.id == id } }

        if (approvedIds.isEmpty() && retestIds.isEmpty()) {
            val target = if (activeDiagnose.output?.items.orEmpty().isNotEmpty()) {
                ForgeMissingTarget("finding")
            } else {
                ForgeMissingTarget("tasks")
            }
            val hint = stringResource(R.string.forge_shell_hint_temper_choice)
            val dimmed = ForgeAction(
                label = stringResource(R.string.forge_shell_act_temper_retest_only),
                verb = "runs",
                command = forgeCmd(action = "revise_and_retest", stepId = activeDiagnose.id),
                missingTarget = target,
                hint = hint,
            )
            return ForgeActions(
                primary = dimmed,
                secondary = listOf(rediagnose, genMoreAction) + olderResult,
                status = ForgeBarState.Missing(target, hint),
                previews = listOf(rediagnose),
            )
        }

        val label = when {
            approvedIds.isNotEmpty() && retestIds.isNotEmpty() ->
                stringResource(R.string.forge_shell_act_temper_revise_retest, approvedIds.size)
            approvedIds.isNotEmpty() ->
                stringResource(R.string.forge_shell_act_temper_revise_only, approvedIds.size)
            else ->
                stringResource(R.string.forge_shell_act_temper_retest_only)
        }
        val estCount = (if (approvedIds.isNotEmpty()) 1 else 0) + retestIds.size
        val primary = ForgeAction(
            label = label,
            verb = "runs",
            command = forgeCmd(
                action = "revise_and_retest",
                stepId = activeDiagnose.id,
                itemIds = approvedIds,
                taskIds = retestIds,
            ),
        )
        return ForgeActions(
            primary = primary,
            secondary = listOf(rediagnose, genMoreAction) + olderResult,
            status = ForgeBarState.Ready(count = estCount),
            previews = listOf(primary, rediagnose, genMoreAction),
        )
    }

    if (diagnoseCommand != null) {
        val diagnoseAction = ForgeAction(
            label = stringResource(R.string.forge_shell_act_temper_diagnose),
            verb = "runs",
            command = diagnoseCommand,
        )
        return ForgeActions(
            primary = diagnoseAction,
            secondary = listOf(writeAction, genMoreAction),
            status = ForgeBarState.Ready(count = 1),
            previews = listOf(diagnoseAction, writeAction, genMoreAction),
        )
    }

    return ForgeActions(
        primary = writeAction,
        secondary = listOf(genMoreAction),
        status = ForgeBarState.Ready(count = selectedTaskIds.size + 1),
        previews = listOf(writeAction, genMoreAction),
    )
}

internal const val BRANCH_DIRECTION_CLEARED_SENTINEL = "__branch_direction_cleared__"

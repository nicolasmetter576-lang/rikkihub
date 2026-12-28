package me.rerere.rikkihub.ui.pages.distill

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete02
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.Favourite
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Undo
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillMaterial
import me.rerere.rikkihub.data.distill.DistillSelectionActionResult
import me.rerere.rikkihub.data.distill.DistillSelectionCandidate
import me.rerere.rikkihub.data.distill.DistillSelectionCandidateAdjustment
import me.rerere.rikkihub.data.distill.DistillSelectionCandidateOrigin
import me.rerere.rikkihub.data.distill.DistillSelectionCandidateStatus
import me.rerere.rikkihub.data.distill.DistillSelectionErrorCodes
import me.rerere.rikkihub.data.distill.DistillSelectionManualAdd
import me.rerere.rikkihub.data.distill.DistillSelectionReadVerification
import me.rerere.rikkihub.data.distill.DistillSelectionReviewAction
import me.rerere.rikkihub.data.distill.DistillSelectionReviewMode
import me.rerere.rikkihub.data.distill.DistillSelectionService
import me.rerere.rikkihub.data.distill.DistillSelectionSourceSummary
import me.rerere.rikkihub.data.distill.DistillSelectionState
import me.rerere.rikkihub.data.distill.DistillSelectionStatus
import me.rerere.rikkihub.data.distill.DistillSelectionTextSlice
import me.rerere.rikkihub.data.distill.DistillTemplateBlock
import me.rerere.rikkihub.data.distill.DistillTextRange
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.FilterChip
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.SwitchSize
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import java.util.UUID

private const val REVIEW_BOUND_STEP = 300
private const val MANUAL_DEFAULT_WINDOW = 1500
private val REVIEW_CONTEXT_STEPS = listOf(0, 300, 1000)

private enum class ReviewCandidateFilter {
    PENDING,
    APPROVED,
    EXCLUDED,
    ALL,
}

private enum class StagedCandidateDecision {
    APPROVE,
    EXCLUDE,
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DistillSelectionReviewPanel(
    state: DistillSelectionState,
    selectionService: DistillSelectionService,
    onResult: (DistillSelectionActionResult) -> Unit,
    onCopyText: (String) -> Unit,
    onShowMessage: (String, Boolean) -> Unit,
    modifier: Modifier = Modifier,
    targetBlocks: List<DistillTemplateBlock> = emptyList(),
    materials: List<DistillMaterial> = emptyList(),
    topContent: (@Composable () -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val editable = state.status == DistillSelectionStatus.AWAITING_REVIEW ||
        state.status == DistillSelectionStatus.PAUSED ||
        state.status == DistillSelectionStatus.NEEDS_INPUT
    val isAwaitingReview = state.status == DistillSelectionStatus.AWAITING_REVIEW

    var stagedDecisions by remember(state.workId, state.seq) {
        mutableStateOf<Map<String, StagedCandidateDecision>>(emptyMap())
    }
    var stagedFocus by remember(state.workId, state.seq) {
        mutableStateOf<Map<String, Boolean>>(emptyMap())
    }
    var stagedAdjustments by remember(state.workId, state.seq) {
        mutableStateOf<Map<String, DistillTextRange>>(emptyMap())
    }
    var stagedManualAdditions by remember(state.workId, state.seq) {
        mutableStateOf<List<DistillSelectionManualAdd>>(emptyList())
    }
    var switchToAuto by remember(state.workId, state.seq) { mutableStateOf(false) }
    var isSubmitting by remember(state.workId) { mutableStateOf(false) }
    var manualAddExpanded by remember(state.workId) { mutableStateOf(false) }
    var selectedMaterialId by remember(state.workId) { mutableStateOf<String?>(null) }

    val pendingCount = remember(state.candidates) {
        state.candidates.count { it.status == DistillSelectionCandidateStatus.PENDING_REVIEW }
    }
    var selectedFilter by remember(state.workId) {
        mutableStateOf(
            if (isAwaitingReview && pendingCount > 0) ReviewCandidateFilter.PENDING
            else ReviewCandidateFilter.ALL,
        )
    }

    LaunchedEffect(state.workId, state.seq, state.status, pendingCount) {
        if (state.status == DistillSelectionStatus.AWAITING_REVIEW && pendingCount > 0) {
            selectedFilter = ReviewCandidateFilter.PENDING
        } else if (selectedFilter == ReviewCandidateFilter.PENDING && pendingCount == 0) {
            selectedFilter = ReviewCandidateFilter.ALL
        }
        if (selectedMaterialId != null && state.sources.none { it.materialId == selectedMaterialId }) {
            selectedMaterialId = null
        }
        if (!editable) {
            manualAddExpanded = false
        }
    }

    val sourceById = remember(state.sources) {
        state.sources.associateBy { it.materialId }
    }

    val availableBlockIds = remember(state.blockQueries, state.sources, state.candidates, state.insufficientBlockIds) {
        buildList {
            val seen = HashSet<String>()
            fun push(id: String?) {
                val cleaned = id?.trim()?.takeIf { it.isNotEmpty() } ?: return
                if (seen.add(cleaned)) add(cleaned)
            }
            state.blockQueries.keys.forEach(::push)
            state.sources.forEach { src -> src.blockIds.forEach(::push) }
            state.candidates.forEach { push(it.blockId) }
            state.insufficientBlockIds.forEach(::push)
        }
    }

    val effectiveApprovedCount = remember(state.candidates, stagedDecisions) {
        state.candidates.count { effectiveCandidateStatus(it, stagedDecisions[it.id]) == DistillSelectionCandidateStatus.APPROVED }
    }
    val effectiveExcludedCount = remember(state.candidates, stagedDecisions) {
        state.candidates.count { effectiveCandidateStatus(it, stagedDecisions[it.id]) == DistillSelectionCandidateStatus.EXCLUDED }
    }

    val filteredCandidates = remember(state.candidates, selectedFilter, selectedMaterialId, stagedDecisions) {
        state.candidates.filter { candidate ->
            if (selectedMaterialId != null && candidate.materialId != selectedMaterialId) {
                return@filter false
            }
            val effective = effectiveCandidateStatus(candidate, stagedDecisions[candidate.id])
            when (selectedFilter) {
                // Keep newly staged decisions visible in Pending so users can adjust before submitting.
                ReviewCandidateFilter.PENDING -> candidate.status == DistillSelectionCandidateStatus.PENDING_REVIEW
                ReviewCandidateFilter.APPROVED -> effective == DistillSelectionCandidateStatus.APPROVED
                ReviewCandidateFilter.EXCLUDED -> effective == DistillSelectionCandidateStatus.EXCLUDED
                ReviewCandidateFilter.ALL -> true
            }
        }
    }

    val stagedApproveCount = remember(stagedDecisions) {
        stagedDecisions.values.count { it == StagedCandidateDecision.APPROVE }
    }
    val stagedExcludeCount = remember(stagedDecisions) {
        stagedDecisions.values.count { it == StagedCandidateDecision.EXCLUDE }
    }
    val stagedChangeCount = stagedDecisions.size +
        stagedFocus.size +
        stagedAdjustments.size +
        stagedManualAdditions.size +
        (if (switchToAuto) 1 else 0)

    fun submitReview(confirmAndContinue: Boolean) {
        if (isSubmitting || !editable) return
        val action = DistillSelectionReviewAction(
            operationId = UUID.randomUUID().toString(),
            expectedSeq = state.seq,
            // Null approveIds on confirmAndContinue instructs backend to approve all remaining non-excluded pending items.
            approveIds = if (confirmAndContinue) {
                null
            } else {
                stagedDecisions.entries
                    .filter { it.value == StagedCandidateDecision.APPROVE }
                    .map { it.key }
            },
            excludeIds = stagedDecisions.entries
                .filter { it.value == StagedCandidateDecision.EXCLUDE }
                .map { it.key },
            adjustments = stagedAdjustments.entries.map { (candidateId, range) ->
                DistillSelectionCandidateAdjustment(
                    candidateId = candidateId,
                    start = range.start,
                    end = range.end,
                )
            },
            focusIds = stagedFocus.entries.filter { it.value }.map { it.key },
            unfocusIds = stagedFocus.entries.filter { !it.value }.map { it.key },
            manualAdditions = stagedManualAdditions,
            switchToAuto = switchToAuto,
            confirmAndContinue = confirmAndContinue,
        )
        isSubmitting = true
        scope.launch {
            try {
                when (val result = selectionService.review(state.workId, action)) {
                    is DistillSelectionActionResult.Updated -> {
                        stagedDecisions = emptyMap()
                        stagedFocus = emptyMap()
                        stagedAdjustments = emptyMap()
                        stagedManualAdditions = emptyList()
                        switchToAuto = false
                        manualAddExpanded = false
                        onResult(result)
                        val msgRes = if (confirmAndContinue) {
                            R.string.distill_selection_review_continued_toast
                        } else {
                            R.string.distill_selection_review_saved_toast
                        }
                        onShowMessage(context.getString(msgRes), false)
                    }
                    is DistillSelectionActionResult.Conflict -> {
                        onResult(result)
                        onShowMessage(
                            context.getString(R.string.distill_selection_error_seq_conflict),
                            true,
                        )
                    }
                    is DistillSelectionActionResult.Rejected -> {
                        onResult(result)
                        onShowMessage(reviewErrorMessage(context, result.errorCode), true)
                    }
                    is DistillSelectionActionResult.NotFound -> {
                        onResult(result)
                        onShowMessage(
                            context.getString(R.string.distill_selection_error_work_not_found),
                            true,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                onShowMessage(
                    context.getString(R.string.distill_selection_error_invalid_state),
                    true,
                )
            } finally {
                isSubmitting = false
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag("distill_selection_review_panel"),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AppSpacing.md, vertical = AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
        if (topContent != null) {
            topContent()
        } else if (state.status == DistillSelectionStatus.NEEDS_INPUT) {
            ReviewNeedsInputBanner(
                insufficientBlockIds = state.insufficientBlockIds,
                targetBlocks = targetBlocks,
            )
        }
        if (isAwaitingReview) {
            ReviewAwaitingBanner(
                pendingCount = pendingCount,
                reviewMode = state.reviewMode,
            )
        }

        // Filter chips + source selector + manual supplement toggle
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = selectedFilter == ReviewCandidateFilter.PENDING,
                    onClick = { selectedFilter = ReviewCandidateFilter.PENDING },
                    label = {
                        Text(
                            text = stringResource(R.string.distill_selection_filter_pending, pendingCount),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    },
                )
                FilterChip(
                    selected = selectedFilter == ReviewCandidateFilter.APPROVED,
                    onClick = { selectedFilter = ReviewCandidateFilter.APPROVED },
                    label = {
                        Text(
                            text = stringResource(R.string.distill_selection_filter_approved, effectiveApprovedCount),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    },
                )
                FilterChip(
                    selected = selectedFilter == ReviewCandidateFilter.EXCLUDED,
                    onClick = { selectedFilter = ReviewCandidateFilter.EXCLUDED },
                    label = {
                        Text(
                            text = stringResource(R.string.distill_selection_filter_excluded, effectiveExcludedCount),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    },
                )
                FilterChip(
                    selected = selectedFilter == ReviewCandidateFilter.ALL,
                    onClick = { selectedFilter = ReviewCandidateFilter.ALL },
                    label = {
                        Text(
                            text = stringResource(R.string.distill_selection_filter_all, state.candidates.size),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    },
                )
            }

            if (state.sources.size > 1 || (editable && state.sources.isNotEmpty())) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    if (state.sources.size > 1) {
                        val sourceOptions = remember(state.sources) {
                            listOf<String?>(null) + state.sources.map { it.materialId }
                        }
                        val allSourcesLabel = stringResource(R.string.distill_selection_review_all_sources)
                        val fallbackBook = stringResource(R.string.distill_untitled)
                        ReviewDropdownPicker(
                            options = sourceOptions,
                            selectedOption = selectedMaterialId,
                            onOptionSelected = { selectedMaterialId = it },
                            optionLabel = { id ->
                                if (id == null) {
                                    allSourcesLabel
                                } else {
                                    val src = sourceById[id]
                                    if (src != null) {
                                        "${src.title.ifBlank { fallbackBook }} (${formatBookChars(context, src.allowedChars)})"
                                    } else {
                                        fallbackBook
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (editable && state.sources.isNotEmpty()) {
                        OutlinedButton(
                            onClick = { manualAddExpanded = !manualAddExpanded },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_selection_review_manual_toggle"),
                        ) {
                            Icon(
                                imageVector = if (manualAddExpanded) HugeIcons.Cancel01 else HugeIcons.Add01,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = stringResource(
                                    if (manualAddExpanded) R.string.distill_selection_close
                                    else R.string.distill_selection_manual_add,
                                ),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }
        }

        if (editable && manualAddExpanded && state.sources.isNotEmpty()) {
            ManualSupplementCard(
                workId = state.workId,
                stateSeq = state.seq,
                materialMode = state.materialMode,
                sources = state.sources,
                materials = materials,
                targetBlocks = targetBlocks,
                availableBlockIds = availableBlockIds,
                selectionService = selectionService,
                onCopyText = onCopyText,
                onAdd = { addition ->
                    stagedManualAdditions = stagedManualAdditions + addition
                    manualAddExpanded = false
                },
            )
        }

        if (stagedManualAdditions.isNotEmpty()) {
            StagedManualAdditionsCard(
                additions = stagedManualAdditions,
                sourceById = sourceById,
                targetBlocks = targetBlocks,
                editable = editable && !isSubmitting,
                onRemove = { index ->
                    stagedManualAdditions = stagedManualAdditions.filterIndexed { i, _ -> i != index }
                },
            )
        }

        if (filteredCandidates.isEmpty()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Text(
                    text = stringResource(R.string.distill_selection_candidates_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 20.dp),
                )
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (candidate in filteredCandidates) {
                    key(candidate.id) {
                        val sourceLen = sourceById[candidate.materialId]?.charLength ?: candidate.range.end
                        ReviewCandidateCard(
                            workId = state.workId,
                            stateSeq = state.seq,
                            candidate = candidate,
                            targetBlocks = targetBlocks,
                            sourceCharLength = sourceLen,
                            editable = editable && !isSubmitting,
                            stagedDecision = stagedDecisions[candidate.id],
                            stagedFocus = stagedFocus[candidate.id],
                            stagedAdjustment = stagedAdjustments[candidate.id],
                            selectionService = selectionService,
                            onCopyText = onCopyText,
                            onApproveClick = {
                                if (candidate.status == DistillSelectionCandidateStatus.EXCLUDED) return@ReviewCandidateCard
                                val next = stagedDecisions.toMutableMap()
                                if (candidate.status == DistillSelectionCandidateStatus.APPROVED) {
                                    next.remove(candidate.id)
                                } else if (next[candidate.id] == StagedCandidateDecision.APPROVE) {
                                    next.remove(candidate.id)
                                } else {
                                    next[candidate.id] = StagedCandidateDecision.APPROVE
                                }
                                stagedDecisions = next
                            },
                            onExcludeClick = {
                                if (candidate.status == DistillSelectionCandidateStatus.EXCLUDED) return@ReviewCandidateCard
                                val next = stagedDecisions.toMutableMap()
                                if (next[candidate.id] == StagedCandidateDecision.EXCLUDE) {
                                    next.remove(candidate.id)
                                } else {
                                    next[candidate.id] = StagedCandidateDecision.EXCLUDE
                                    if (candidate.id in stagedAdjustments) {
                                        stagedAdjustments = stagedAdjustments - candidate.id
                                    }
                                    if (candidate.id in stagedFocus) {
                                        stagedFocus = stagedFocus - candidate.id
                                    }
                                }
                                stagedDecisions = next
                            },
                            onFocusToggle = {
                                if (candidate.status == DistillSelectionCandidateStatus.EXCLUDED) return@ReviewCandidateCard
                                val currentFocus = stagedFocus[candidate.id] ?: candidate.isFocus
                                val nextFocus = !currentFocus
                                val nextMap = stagedFocus.toMutableMap()
                                if (nextFocus == candidate.isFocus) {
                                    nextMap.remove(candidate.id)
                                } else {
                                    nextMap[candidate.id] = nextFocus
                                }
                                stagedFocus = nextMap
                            },
                            onAdjustmentChange = { nextRange ->
                                val nextMap = stagedAdjustments.toMutableMap()
                                if (nextRange == null || nextRange == candidate.range) {
                                    nextMap.remove(candidate.id)
                                } else {
                                    nextMap[candidate.id] = nextRange
                                }
                                stagedAdjustments = nextMap
                            },
                        )
                    }
                }
            }
        }
        }

        if (editable) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            ReviewActionFooterCard(
                reviewMode = state.reviewMode,
                isAwaitingReview = isAwaitingReview,
                switchToAuto = switchToAuto,
                onSwitchToAutoChange = { switchToAuto = it },
                stagedApproveCount = stagedApproveCount,
                stagedExcludeCount = stagedExcludeCount,
                stagedAdjustCount = stagedAdjustments.size,
                stagedManualCount = stagedManualAdditions.size,
                stagedFocusCount = stagedFocus.size,
                stagedChangeCount = stagedChangeCount,
                isSubmitting = isSubmitting,
                onSaveDraft = { submitReview(confirmAndContinue = false) },
                onConfirmContinue = { submitReview(confirmAndContinue = true) },
            )
        }
    }
}

@Composable
private fun ReviewAwaitingBanner(
    pendingCount: Int,
    reviewMode: DistillSelectionReviewMode,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Alert02,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.secondary,
                )
                Text(
                    text = stringResource(R.string.distill_selection_review_banner_title, pendingCount),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            val modeDescRes = when (reviewMode) {
                DistillSelectionReviewMode.EVERY_TIME -> R.string.distill_selection_review_every_time_desc
                DistillSelectionReviewMode.FIRST_ONLY -> R.string.distill_selection_review_first_only_desc
                DistillSelectionReviewMode.AUTO -> null
            }
            if (modeDescRes != null) {
                Text(
                    text = stringResource(modeDescRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Text(
                text = stringResource(R.string.distill_selection_review_banner_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f),
            )
        }
    }
}

@Composable
private fun ReviewNeedsInputBanner(
    insufficientBlockIds: List<String>,
    targetBlocks: List<DistillTemplateBlock>,
) {
    val context = LocalContext.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_selection_needs_input_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(
                text = stringResource(R.string.distill_selection_needs_input_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            if (insufficientBlockIds.isNotEmpty()) {
                val names = insufficientBlockIds.joinToString("、") {
                    reviewBlockLabel(context, it, targetBlocks)
                }
                Text(
                    text = stringResource(R.string.distill_selection_insufficient_blocks, names),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReviewCandidateCard(
    workId: String,
    stateSeq: Long,
    candidate: DistillSelectionCandidate,
    targetBlocks: List<DistillTemplateBlock>,
    sourceCharLength: Int,
    editable: Boolean,
    stagedDecision: StagedCandidateDecision?,
    stagedFocus: Boolean?,
    stagedAdjustment: DistillTextRange?,
    selectionService: DistillSelectionService,
    onCopyText: (String) -> Unit,
    onApproveClick: () -> Unit,
    onExcludeClick: () -> Unit,
    onFocusToggle: () -> Unit,
    onAdjustmentChange: (DistillTextRange?) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val effectiveStatus = effectiveCandidateStatus(candidate, stagedDecision)
    val effectiveFocus = stagedFocus ?: candidate.isFocus
    val effectiveRange = stagedAdjustment ?: candidate.range
    val maxOffset = maxOf(sourceCharLength, candidate.range.end)
    val serverExcluded = candidate.status == DistillSelectionCandidateStatus.EXCLUDED
    val canEditCandidate = editable && !serverExcluded

    var textOpen by remember(workId, candidate.id) { mutableStateOf(false) }
    var contextChars by remember(workId, candidate.id) { mutableIntStateOf(0) }
    var textSlice by remember(workId, candidate.id) { mutableStateOf<DistillSelectionTextSlice?>(null) }
    var loadingText by remember(workId, candidate.id) { mutableStateOf(false) }
    var textError by remember(workId, candidate.id) { mutableStateOf<String?>(null) }

    var adjustOpen by remember(workId, candidate.id) { mutableStateOf(false) }
    var startInput by remember(workId, candidate.id, stateSeq) { mutableStateOf(effectiveRange.start.toString()) }
    var endInput by remember(workId, candidate.id, stateSeq) { mutableStateOf(effectiveRange.end.toString()) }
    var adjPreviewSlice by remember(workId, candidate.id, stateSeq) { mutableStateOf<DistillSelectionTextSlice?>(null) }
    var adjPreviewRequested by remember(workId, candidate.id, stateSeq) { mutableStateOf(false) }
    var loadingAdjPreview by remember(workId, candidate.id, stateSeq) { mutableStateOf(false) }
    var adjPreviewError by remember(workId, candidate.id, stateSeq) { mutableStateOf<String?>(null) }

    LaunchedEffect(effectiveStatus) {
        if (effectiveStatus == DistillSelectionCandidateStatus.EXCLUDED) {
            adjustOpen = false
        }
    }

    LaunchedEffect(textOpen, workId, stateSeq, candidate.id, contextChars) {
        if (!textOpen) return@LaunchedEffect
        loadingText = true
        textError = null
        try {
            textSlice = selectionService.readCandidateText(
                workId = workId,
                candidateId = candidate.id,
                contextChars = contextChars,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            textError = context.getString(R.string.distill_selection_reader_empty)
        } finally {
            loadingText = false
        }
    }

    val containerColor = when (effectiveStatus) {
        DistillSelectionCandidateStatus.EXCLUDED -> MaterialTheme.colorScheme.surfaceContainerLowest
        DistillSelectionCandidateStatus.PENDING_REVIEW -> MaterialTheme.colorScheme.surfaceContainerLow
        DistillSelectionCandidateStatus.APPROVED -> MaterialTheme.colorScheme.surfaceContainerLow
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_selection_candidate_${candidate.id}"),
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Badges (no internal UUID/ID exposed)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ReviewPill(
                    text = stringResource(candidateStatusLabelRes(effectiveStatus)),
                    containerColor = when (effectiveStatus) {
                        DistillSelectionCandidateStatus.APPROVED -> MaterialTheme.colorScheme.primaryContainer
                        DistillSelectionCandidateStatus.EXCLUDED -> MaterialTheme.colorScheme.errorContainer
                        DistillSelectionCandidateStatus.PENDING_REVIEW -> MaterialTheme.colorScheme.secondaryContainer
                    },
                    contentColor = when (effectiveStatus) {
                        DistillSelectionCandidateStatus.APPROVED -> MaterialTheme.colorScheme.onPrimaryContainer
                        DistillSelectionCandidateStatus.EXCLUDED -> MaterialTheme.colorScheme.onErrorContainer
                        DistillSelectionCandidateStatus.PENDING_REVIEW -> MaterialTheme.colorScheme.onSecondaryContainer
                    },
                )
                if (effectiveFocus) {
                    ReviewPill(
                        text = stringResource(R.string.distill_selection_badge_focus),
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }
                ReviewPill(
                    text = reviewBlockLabel(context, candidate.blockId, targetBlocks),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ReviewPill(
                    text = stringResource(candidateOriginLabelRes(candidate.origin)),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (candidate.roundIndex > 0) {
                    ReviewPill(
                        text = stringResource(R.string.distill_selection_review_round_badge, candidate.roundIndex),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (candidate.readVerification != DistillSelectionReadVerification.UNREAD) {
                    val verified = candidate.readVerification == DistillSelectionReadVerification.VERIFIED
                    ReviewPill(
                        text = stringResource(
                            if (verified) R.string.distill_selection_read_verified
                            else R.string.distill_selection_read_unverified,
                        ),
                        containerColor = if (verified) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                        },
                        contentColor = if (verified) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                    )
                }
                if (stagedAdjustment != null) {
                    ReviewPill(
                        text = stringResource(R.string.distill_selection_candidate_adjusted_badge),
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }

            // Source, chapter, and UTF-16 position
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (candidate.sectionTitle.isNotBlank()) {
                        "${candidate.materialTitle} · ${candidate.sectionTitle}"
                    } else {
                        candidate.materialTitle
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(
                        R.string.distill_selection_candidate_pos,
                        effectiveRange.start,
                        effectiveRange.end,
                        formatBookChars(context, effectiveRange.length),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Description and reasons
            if (candidate.description.isNotBlank()) {
                Text(
                    text = candidate.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            if (candidate.reasons.isNotEmpty()) {
                Text(
                    text = stringResource(
                        R.string.distill_selection_candidate_reason_prefix,
                        candidate.reasons.joinToString("；"),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Action row (wraps cleanly on narrow screens)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = { textOpen = !textOpen },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = if (textOpen) HugeIcons.ViewOff else HugeIcons.Eye,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(
                            if (textOpen) R.string.distill_selection_review_hide_text
                            else R.string.distill_selection_candidate_read_text,
                        ),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }

                if (canEditCandidate) {
                    val approvedActive = effectiveStatus == DistillSelectionCandidateStatus.APPROVED
                    OutlinedButton(
                        onClick = onApproveClick,
                        colors = if (approvedActive) {
                            ButtonDefaults.outlinedButtonColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        } else {
                            ButtonDefaults.outlinedButtonColors()
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Tick01,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.distill_selection_candidate_approve),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }

                    val excludedActive = effectiveStatus == DistillSelectionCandidateStatus.EXCLUDED
                    OutlinedButton(
                        onClick = onExcludeClick,
                        colors = if (excludedActive) {
                            ButtonDefaults.outlinedButtonColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        } else {
                            ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            )
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.distill_selection_candidate_exclude),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }

                    if (!excludedActive) {
                        OutlinedButton(
                            onClick = onFocusToggle,
                            colors = if (effectiveFocus) {
                                ButtonDefaults.outlinedButtonColors(
                                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                            } else {
                                ButtonDefaults.outlinedButtonColors()
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Favourite,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = stringResource(
                                    if (effectiveFocus) R.string.distill_selection_candidate_unmark_focus
                                    else R.string.distill_selection_candidate_mark_focus,
                                ),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }

                        OutlinedButton(
                            onClick = {
                                if (!adjustOpen) {
                                    startInput = effectiveRange.start.toString()
                                    endInput = effectiveRange.end.toString()
                                }
                                adjustOpen = !adjustOpen
                            },
                            colors = if (adjustOpen || stagedAdjustment != null) {
                                ButtonDefaults.outlinedButtonColors(
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            } else {
                                ButtonDefaults.outlinedButtonColors()
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Settings02,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.distill_selection_candidate_adjust),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }

            // Boundary adjustment editor
            if (canEditCandidate && adjustOpen && effectiveStatus != DistillSelectionCandidateStatus.EXCLUDED) {
                val parsedStart = startInput.trim().toIntOrNull()
                val parsedEnd = endInput.trim().toIntOrNull()
                val inputValid = parsedStart != null &&
                    parsedEnd != null &&
                    parsedStart >= 0 &&
                    parsedEnd > parsedStart &&
                    (maxOffset <= 0 || parsedEnd <= maxOffset)
                val isShrunk = effectiveRange.start > candidate.range.start ||
                    effectiveRange.end < candidate.range.end

                fun applyStepBounds(nextStartRaw: Int, nextEndRaw: Int) {
                    val safeMax = maxOffset.coerceAtLeast(1)
                    val clampedStart = nextStartRaw.coerceIn(0, (safeMax - 1).coerceAtLeast(0))
                    val clampedEnd = nextEndRaw.coerceIn(clampedStart + 1, safeMax)
                    startInput = clampedStart.toString()
                    endInput = clampedEnd.toString()
                    adjPreviewSlice = null
                    adjPreviewRequested = false
                    adjPreviewError = null
                    if (clampedStart == candidate.range.start && clampedEnd == candidate.range.end) {
                        onAdjustmentChange(null)
                    } else {
                        onAdjustmentChange(DistillTextRange(clampedStart, clampedEnd))
                    }
                }

                fun syncFromText(rawStart: String, rawEnd: String) {
                    startInput = rawStart
                    endInput = rawEnd
                    adjPreviewSlice = null
                    adjPreviewRequested = false
                    adjPreviewError = null
                    val s = rawStart.trim().toIntOrNull() ?: return
                    val e = rawEnd.trim().toIntOrNull() ?: return
                    if (s >= 0 && e > s && (maxOffset <= 0 || e <= maxOffset)) {
                        if (s == candidate.range.start && e == candidate.range.end) {
                            onAdjustmentChange(null)
                        } else {
                            onAdjustmentChange(DistillTextRange(s, e))
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_selection_bounds_section),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Medium,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = startInput,
                                onValueChange = { syncFromText(it.filter(Char::isDigit), endInput) },
                                modifier = Modifier.weight(1f),
                                label = {
                                    Text(
                                        text = stringResource(R.string.distill_selection_review_start_offset_label),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                isError = !inputValid,
                            )
                            OutlinedTextField(
                                value = endInput,
                                onValueChange = { syncFromText(startInput, it.filter(Char::isDigit)) },
                                modifier = Modifier.weight(1f),
                                label = {
                                    Text(
                                        text = stringResource(R.string.distill_selection_review_end_offset_label),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                isError = !inputValid,
                            )
                        }

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedButton(
                                onClick = { applyStepBounds(effectiveRange.start - REVIEW_BOUND_STEP, effectiveRange.end) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_selection_review_expand_before, REVIEW_BOUND_STEP),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            OutlinedButton(
                                onClick = { applyStepBounds(effectiveRange.start + REVIEW_BOUND_STEP, effectiveRange.end) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_selection_review_shrink_before, REVIEW_BOUND_STEP),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            OutlinedButton(
                                onClick = { applyStepBounds(effectiveRange.start, effectiveRange.end - REVIEW_BOUND_STEP) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_selection_review_shrink_after, REVIEW_BOUND_STEP),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            OutlinedButton(
                                onClick = { applyStepBounds(effectiveRange.start, effectiveRange.end + REVIEW_BOUND_STEP) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_selection_review_expand_after, REVIEW_BOUND_STEP),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            if (stagedAdjustment != null || startInput != candidate.range.start.toString() || endInput != candidate.range.end.toString()) {
                                TextButton(
                                    onClick = {
                                        startInput = candidate.range.start.toString()
                                        endInput = candidate.range.end.toString()
                                        onAdjustmentChange(null)
                                        adjPreviewSlice = null
                                        adjPreviewRequested = false
                                        adjPreviewError = null
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.Undo,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = stringResource(R.string.distill_selection_bounds_reset),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                        }

                        if (!inputValid) {
                            Text(
                                text = stringResource(R.string.distill_selection_manual_add_invalid_range),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }

                        if (isShrunk) {
                            Row(
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Alert02,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .padding(top = 2.dp)
                                        .size(14.dp),
                                    tint = MaterialTheme.colorScheme.error,
                                )
                                Text(
                                    text = stringResource(R.string.distill_selection_bounds_shrink_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }

                        OutlinedButton(
                            onClick = {
                                val s = parsedStart ?: return@OutlinedButton
                                val e = parsedEnd ?: return@OutlinedButton
                                loadingAdjPreview = true
                                adjPreviewError = null
                                adjPreviewRequested = true
                                scope.launch {
                                    try {
                                        adjPreviewSlice = selectionService.readAllowedText(
                                            workId = workId,
                                            materialId = candidate.materialId,
                                            start = s,
                                            end = e,
                                        )
                                    } catch (ex: CancellationException) {
                                        throw ex
                                    } catch (_: Throwable) {
                                        adjPreviewError = context.getString(R.string.distill_selection_reader_empty)
                                    } finally {
                                        loadingAdjPreview = false
                                    }
                                }
                            },
                            enabled = inputValid && !loadingAdjPreview,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            if (loadingAdjPreview) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Icon(
                                    imageVector = HugeIcons.Eye,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.distill_selection_bounds_preview_btn),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }

                        if (adjPreviewError != null) {
                            Text(
                                text = adjPreviewError!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        } else if (adjPreviewRequested && !loadingAdjPreview) {
                            SelectionTextSliceBox(
                                slice = adjPreviewSlice,
                                onCopyText = onCopyText,
                            )
                        }
                    }
                }
            }

            // On-demand original text reader
            if (textOpen) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (ctx in REVIEW_CONTEXT_STEPS) {
                            FilterChip(
                                selected = contextChars == ctx,
                                onClick = { contextChars = ctx },
                                label = {
                                    Text(
                                        text = if (ctx == 0) {
                                            stringResource(R.string.distill_selection_review_context_none)
                                        } else {
                                            stringResource(R.string.distill_selection_review_context_chars, ctx)
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                },
                            )
                        }
                    }

                    when {
                        loadingText -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(vertical = 8.dp),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                                Text(
                                    text = stringResource(R.string.distill_selection_reader_loading),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        textError != null -> {
                            Text(
                                text = textError!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        else -> {
                            SelectionTextSliceBox(
                                slice = textSlice,
                                onCopyText = onCopyText,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ManualSupplementCard(
    workId: String,
    stateSeq: Long,
    materialMode: String,
    sources: List<DistillSelectionSourceSummary>,
    materials: List<DistillMaterial>,
    targetBlocks: List<DistillTemplateBlock>,
    availableBlockIds: List<String>,
    selectionService: DistillSelectionService,
    onCopyText: (String) -> Unit,
    onAdd: (DistillSelectionManualAdd) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isAssignedMode = materialMode == DistillSelectionService.MODE_ASSIGNED

    var selectedMaterialId by remember(workId, sources) {
        mutableStateOf(sources.firstOrNull()?.materialId ?: "")
    }
    LaunchedEffect(sources) {
        if (sources.none { it.materialId == selectedMaterialId }) {
            selectedMaterialId = sources.firstOrNull()?.materialId ?: ""
        }
    }
    val selectedSource = sources.firstOrNull { it.materialId == selectedMaterialId } ?: return
    val selectedMaterial = remember(materials, selectedMaterialId) {
        materials.firstOrNull { it.id == selectedMaterialId }
    }
    val materialSections = remember(selectedMaterial) {
        selectedMaterial?.sections?.filter { it.end > it.start }.orEmpty()
    }
    val maxLen = selectedSource.charLength.coerceAtLeast(0)
    val unassignedInAssignedMode = isAssignedMode && selectedSource.blockIds.isEmpty()

    val blockOptions = remember(isAssignedMode, selectedSource.blockIds, availableBlockIds) {
        if (isAssignedMode) {
            if (selectedSource.blockIds.size <= 1) {
                selectedSource.blockIds.map<String, String?> { it }
            } else {
                listOf<String?>(null) + selectedSource.blockIds
            }
        } else {
            listOf<String?>(null) + availableBlockIds
        }
    }

    var selectedBlockId by remember(selectedMaterialId, blockOptions) {
        mutableStateOf(blockOptions.firstOrNull())
    }
    var selectedSectionIndex by remember(selectedMaterialId, materialSections) {
        mutableStateOf(if (materialSections.isNotEmpty()) 0 else null)
    }
    var startInput by remember(selectedMaterialId, materialSections) {
        val initStart = materialSections.firstOrNull()?.start ?: 0
        mutableStateOf(initStart.toString())
    }
    var endInput by remember(selectedMaterialId, materialSections) {
        val firstSec = materialSections.firstOrNull()
        val initialEnd = if (firstSec != null) {
            minOf(firstSec.end, firstSec.start + MANUAL_DEFAULT_WINDOW)
        } else if (maxLen > 0) {
            minOf(MANUAL_DEFAULT_WINDOW, maxLen)
        } else {
            MANUAL_DEFAULT_WINDOW
        }
        mutableStateOf(initialEnd.coerceAtLeast(1).toString())
    }
    var offsetsExpanded by remember(selectedMaterialId, materialSections) {
        mutableStateOf(materialSections.isEmpty())
    }
    var note by remember(workId) { mutableStateOf("") }
    var markAsFocus by remember(workId) { mutableStateOf(true) }
    var previewSlice by remember(workId, stateSeq, selectedMaterialId) {
        mutableStateOf<DistillSelectionTextSlice?>(null)
    }
    var previewRequested by remember(workId, stateSeq, selectedMaterialId) { mutableStateOf(false) }
    var loadingPreview by remember(workId, stateSeq, selectedMaterialId) { mutableStateOf(false) }
    var previewError by remember(workId, stateSeq, selectedMaterialId) { mutableStateOf<String?>(null) }

    val parsedStart = startInput.trim().toIntOrNull()
    val parsedEnd = endInput.trim().toIntOrNull()
    val rangeValid = !unassignedInAssignedMode &&
        parsedStart != null &&
        parsedEnd != null &&
        parsedStart >= 0 &&
        parsedEnd > parsedStart &&
        (maxLen <= 0 || parsedEnd <= maxLen)

    fun shiftWindow(direction: Int) {
        if (maxLen <= 0) return
        val curStart = (parsedStart ?: 0).coerceIn(0, (maxLen - 1).coerceAtLeast(0))
        val curEnd = (parsedEnd ?: minOf(MANUAL_DEFAULT_WINDOW, maxLen)).coerceIn(curStart + 1, maxLen)
        val windowSize = (curEnd - curStart).coerceIn(200, 10_000)
        val nextStart = if (direction < 0) {
            (curStart - windowSize).coerceAtLeast(0)
        } else {
            curEnd.coerceAtMost((maxLen - 1).coerceAtLeast(0))
        }
        val nextEnd = (nextStart + windowSize).coerceAtMost(maxLen).coerceAtLeast(nextStart + 1)
        startInput = nextStart.toString()
        endInput = nextEnd.toString()
        previewSlice = null
        previewRequested = false
        previewError = null
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_selection_manual_add_card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_selection_manual_add_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )

            // Material picker
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.distill_selection_manual_add_source),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (sources.size > 1) {
                    val fallbackBook = stringResource(R.string.distill_untitled)
                    ReviewDropdownPicker(
                        options = sources.map { it.materialId },
                        selectedOption = selectedMaterialId,
                        onOptionSelected = { nextId ->
                            selectedMaterialId = nextId
                            previewSlice = null
                            previewRequested = false
                            previewError = null
                        },
                        optionLabel = { id ->
                            val src = sources.firstOrNull { it.materialId == id }
                            if (src != null) {
                                "${src.title.ifBlank { fallbackBook }} (${formatBookChars(context, src.allowedChars)})"
                            } else {
                                fallbackBook
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Text(
                        text = "${selectedSource.title} · ${formatBookChars(context, selectedSource.allowedChars)}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            if (unassignedInAssignedMode) {
                Text(
                    text = stringResource(R.string.distill_selection_review_unassigned_source_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else if (blockOptions.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.distill_selection_manual_add_block),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ReviewDropdownPicker(
                        options = blockOptions,
                        selectedOption = selectedBlockId,
                        onOptionSelected = { selectedBlockId = it },
                        optionLabel = { id -> reviewBlockLabel(context, id, targetBlocks) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // Chapter locator (plain-language primary way to locate passages)
            if (!unassignedInAssignedMode && materialSections.isNotEmpty()) {
                val chapterIndicesList = remember(materialSections) { materialSections.indices.toList() }
                val placeholderChapter = stringResource(R.string.distill_mat_pick_chapter_placeholder)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = placeholderChapter,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ReviewDropdownPicker(
                        options = chapterIndicesList,
                        selectedOption = selectedSectionIndex ?: 0,
                        onOptionSelected = { idx ->
                            selectedSectionIndex = idx
                            val sec = materialSections[idx]
                            startInput = sec.start.toString()
                            endInput = sec.end.toString()
                            previewSlice = null
                            previewRequested = false
                            previewError = null
                        },
                        optionLabel = { idx ->
                            val sec = materialSections[idx]
                            val title = sec.title.ifBlank {
                                sec.preview.ifBlank {
                                    context.getString(R.string.distill_book_section_fallback, idx + 1)
                                }
                            }
                            "$title (${formatBookChars(context, sec.end - sec.start)})"
                        },
                        modifier = Modifier.fillMaxWidth().testTag("distill_selection_manual_chapter_picker"),
                    )
                }
            }

            // Optional fine-grained offset adjustment (collapsed by default when chapters exist)
            if (!unassignedInAssignedMode) {
                if (materialSections.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { offsetsExpanded = !offsetsExpanded }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        val rangeLen = if (parsedStart != null && parsedEnd != null && parsedEnd > parsedStart) {
                            formatBookChars(context, parsedEnd - parsedStart)
                        } else {
                            ""
                        }
                        Text(
                            text = if (rangeLen.isNotEmpty()) {
                                "${stringResource(R.string.distill_mat_manual_adjust_offsets)} · $rangeLen"
                            } else {
                                stringResource(R.string.distill_mat_manual_adjust_offsets)
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Icon(
                            imageVector = if (offsetsExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                if (offsetsExpanded) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = startInput,
                            onValueChange = {
                                startInput = it.filter(Char::isDigit)
                                previewSlice = null
                                previewRequested = false
                                previewError = null
                            },
                            modifier = Modifier.weight(1f),
                            label = {
                                Text(
                                    text = stringResource(R.string.distill_selection_review_start_offset_label),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                        OutlinedTextField(
                            value = endInput,
                            onValueChange = {
                                endInput = it.filter(Char::isDigit)
                                previewSlice = null
                                previewRequested = false
                                previewError = null
                            },
                            modifier = Modifier.weight(1f),
                            label = {
                                Text(
                                    text = stringResource(R.string.distill_selection_review_end_offset_label),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                    }

                    if (maxLen > 0) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedButton(
                                onClick = { shiftWindow(-1) },
                                enabled = (parsedStart ?: 0) > 0,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_selection_review_prev_window),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            OutlinedButton(
                                onClick = { shiftWindow(1) },
                                enabled = (parsedEnd ?: 0) < maxLen,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_selection_review_next_window),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                }
            }

            OutlinedTextField(
                value = note,
                onValueChange = { note = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.distill_selection_manual_add_note_hint)) },
                singleLine = true,
                enabled = !unassignedInAssignedMode,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val focusSwitchLabel = stringResource(R.string.distill_selection_manual_add_focus)
                Text(
                    text = focusSwitchLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = markAsFocus,
                    onCheckedChange = { markAsFocus = it },
                    size = SwitchSize.Small,
                    enabled = !unassignedInAssignedMode,
                    contentDescription = focusSwitchLabel,
                )
            }

            if (!unassignedInAssignedMode && !rangeValid) {
                Text(
                    text = stringResource(R.string.distill_selection_manual_add_invalid_range),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else if (previewRequested && !loadingPreview && previewError == null && (previewSlice == null || previewSlice!!.segments.isEmpty())) {
                Text(
                    text = stringResource(R.string.distill_selection_error_range_outside_allowed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        val s = parsedStart ?: return@OutlinedButton
                        val e = parsedEnd ?: return@OutlinedButton
                        loadingPreview = true
                        previewError = null
                        previewRequested = true
                        scope.launch {
                            try {
                                previewSlice = selectionService.readAllowedText(
                                    workId = workId,
                                    materialId = selectedMaterialId,
                                    start = s,
                                    end = e,
                                )
                            } catch (ex: CancellationException) {
                                throw ex
                            } catch (_: Throwable) {
                                previewError = context.getString(R.string.distill_selection_reader_empty)
                            } finally {
                                loadingPreview = false
                            }
                        }
                    },
                    enabled = rangeValid && !loadingPreview,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    if (loadingPreview) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(
                            imageVector = HugeIcons.Eye,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.distill_selection_bounds_preview_btn),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }

                Button(
                    onClick = {
                        val s = parsedStart ?: return@Button
                        val e = parsedEnd ?: return@Button
                        onAdd(
                            DistillSelectionManualAdd(
                                materialId = selectedMaterialId,
                                start = s,
                                end = e,
                                blockId = selectedBlockId,
                                isFocus = markAsFocus,
                                note = note.trim(),
                            ),
                        )
                        note = ""
                        previewSlice = null
                        previewRequested = false
                    },
                    enabled = rangeValid,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Add01,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.distill_selection_manual_add_confirm),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            if (previewError != null) {
                Text(
                    text = previewError!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else if (previewRequested && !loadingPreview && previewSlice != null && previewSlice!!.segments.isNotEmpty()) {
                SelectionTextSliceBox(
                    slice = previewSlice,
                    onCopyText = onCopyText,
                )
            }
        }
    }
}

@Composable
private fun StagedManualAdditionsCard(
    additions: List<DistillSelectionManualAdd>,
    sourceById: Map<String, DistillSelectionSourceSummary>,
    targetBlocks: List<DistillTemplateBlock>,
    editable: Boolean,
    onRemove: (Int) -> Unit,
) {
    val context = LocalContext.current
    val fallbackBook = stringResource(R.string.distill_untitled)
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_selection_review_staged_adds, additions.size),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
            )
            additions.forEachIndexed { index, item ->
                val title = sourceById[item.materialId]?.title?.takeIf { it.isNotBlank() } ?: fallbackBook
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = "$title · ${item.start}–${item.end}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val detailParts = buildList {
                                add(reviewBlockLabel(context, item.blockId, targetBlocks))
                                if (item.isFocus) {
                                    add(context.getString(R.string.distill_selection_badge_focus))
                                }
                                if (item.note.isNotBlank()) {
                                    add(item.note)
                                }
                            }
                            Text(
                                text = detailParts.joinToString(" · "),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (editable) {
                            IconButton(
                                onClick = { onRemove(index) },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Delete02,
                                    contentDescription = stringResource(R.string.distill_selection_review_remove_staged),
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.error,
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
private fun SelectionTextSliceBox(
    slice: DistillSelectionTextSlice?,
    onCopyText: (String) -> Unit,
) {
    if (slice == null || slice.segments.isEmpty()) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Text(
                text = stringResource(R.string.distill_selection_reader_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(10.dp),
            )
        }
        return
    }

    val fullText = remember(slice.segments) {
        slice.segments.joinToString("\n\n---\n\n") { it.text }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                if (slice.hasGaps || slice.segments.size > 1) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Alert02,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.secondary,
                        )
                        Text(
                            text = stringResource(R.string.distill_selection_reader_gap_marker),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    }
                } else {
                    val only = slice.segments.first()
                    Text(
                        text = "${only.range.start}–${only.range.end}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }

                TextButton(
                    onClick = { onCopyText(fullText) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Copy01,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.distill_selection_reader_copy),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }

            slice.segments.forEachIndexed { idx, seg ->
                if (idx > 0) {
                    Text(
                        text = stringResource(R.string.distill_selection_reader_gap_marker),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (seg.sectionTitle.isNotBlank() || slice.segments.size > 1) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = seg.sectionTitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "${seg.range.start}–${seg.range.end}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    SelectionContainer {
                        Text(
                            text = seg.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReviewActionFooterCard(
    reviewMode: DistillSelectionReviewMode,
    isAwaitingReview: Boolean,
    switchToAuto: Boolean,
    onSwitchToAutoChange: (Boolean) -> Unit,
    stagedApproveCount: Int,
    stagedExcludeCount: Int,
    stagedAdjustCount: Int,
    stagedManualCount: Int,
    stagedFocusCount: Int,
    stagedChangeCount: Int,
    isSubmitting: Boolean,
    onSaveDraft: () -> Unit,
    onConfirmContinue: () -> Unit,
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    val imeVisible = WindowInsets.isImeVisible
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_selection_review_footer"),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.md, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!imeVisible && reviewMode != DistillSelectionReviewMode.AUTO) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val switchLabel = stringResource(R.string.distill_selection_review_switch_to_auto)
                    Text(
                        text = switchLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = switchToAuto,
                        onCheckedChange = onSwitchToAutoChange,
                        size = SwitchSize.Small,
                        enabled = !isSubmitting,
                        contentDescription = switchLabel,
                    )
                }
            }

            if (!imeVisible) {
                val hasCandidateChanges = stagedApproveCount > 0 ||
                    stagedExcludeCount > 0 ||
                    stagedAdjustCount > 0 ||
                    stagedManualCount > 0 ||
                    stagedFocusCount > 0
                if (hasCandidateChanges) {
                    val baseSummary = stringResource(
                        R.string.distill_selection_review_staged_summary,
                        stagedApproveCount,
                        stagedExcludeCount,
                        stagedAdjustCount,
                        stagedManualCount,
                    )
                    val summaryText = if (stagedFocusCount > 0) {
                        "$baseSummary · ${stringResource(R.string.distill_selection_badge_focus)} $stagedFocusCount"
                    } else {
                        baseSummary
                    }
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (isAwaitingReview) {
                    Text(
                        text = stringResource(R.string.distill_selection_review_confirm_remaining_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (imeVisible) {
                    TextButton(
                        onClick = { keyboardController?.hide() },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_mat_hide_keyboard),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
                OutlinedButton(
                    onClick = {
                        keyboardController?.hide()
                        onSaveDraft()
                    },
                    enabled = stagedChangeCount > 0 && !isSubmitting,
                    modifier = Modifier.testTag("distill_selection_review_save_btn"),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.FloppyDisk,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.distill_selection_review_save_draft),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Button(
                    onClick = {
                        keyboardController?.hide()
                        onConfirmContinue()
                    },
                    enabled = !isSubmitting,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("distill_selection_review_confirm_btn"),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    if (isSubmitting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                    } else {
                        Icon(
                            imageVector = HugeIcons.Play,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.distill_selection_review_confirm_continue),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun <T> ReviewDropdownPicker(
    options: List<T>,
    selectedOption: T,
    onOptionSelected: (T) -> Unit,
    optionLabel: (T) -> String,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        Surface(
            onClick = { expanded = true },
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = optionLabel(selectedOption),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            options.forEach { option ->
                val isSelected = option == selectedOption
                DropdownMenuItem(
                    text = {
                        Text(
                            text = optionLabel(option),
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    trailingIcon = if (isSelected) {
                        { Icon(HugeIcons.Tick01, null, modifier = Modifier.size(16.dp)) }
                    } else null,
                    onClick = {
                        expanded = false
                        onOptionSelected(option)
                    },
                )
            }
        }
    }
}

@Composable
private fun ReviewPill(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

private fun effectiveCandidateStatus(
    candidate: DistillSelectionCandidate,
    staged: StagedCandidateDecision?,
): DistillSelectionCandidateStatus = when {
    candidate.status == DistillSelectionCandidateStatus.EXCLUDED -> DistillSelectionCandidateStatus.EXCLUDED
    staged == StagedCandidateDecision.APPROVE -> DistillSelectionCandidateStatus.APPROVED
    staged == StagedCandidateDecision.EXCLUDE -> DistillSelectionCandidateStatus.EXCLUDED
    else -> candidate.status
}

private fun reviewBlockLabel(
    context: Context,
    blockId: String?,
    targetBlocks: List<DistillTemplateBlock>,
): String {
    if (blockId.isNullOrBlank()) {
        return context.getString(R.string.distill_selection_badge_general_block)
    }
    val block = targetBlocks.firstOrNull { it.id == blockId }
    if (block != null) {
        if (block.title.isNotBlank()) return block.title
        distillBuiltInBlockLabelRes(block.key)?.let { return context.getString(it) }
    }
    distillBuiltInBlockLabelRes(blockId)?.let { return context.getString(it) }
    return context.getString(R.string.distill_mat_unnamed_block)
}

@StringRes
private fun candidateStatusLabelRes(status: DistillSelectionCandidateStatus): Int = when (status) {
    DistillSelectionCandidateStatus.PENDING_REVIEW -> R.string.distill_selection_candidate_status_pending
    DistillSelectionCandidateStatus.APPROVED -> R.string.distill_selection_candidate_status_approved
    DistillSelectionCandidateStatus.EXCLUDED -> R.string.distill_selection_candidate_status_excluded
}

@StringRes
private fun candidateOriginLabelRes(origin: DistillSelectionCandidateOrigin): Int = when (origin) {
    DistillSelectionCandidateOrigin.SEARCH -> R.string.distill_selection_origin_search
    DistillSelectionCandidateOrigin.FOLLOWUP_SEARCH -> R.string.distill_selection_origin_followup
    DistillSelectionCandidateOrigin.EXPAND -> R.string.distill_selection_origin_expand
    DistillSelectionCandidateOrigin.MANUAL_FOCUS -> R.string.distill_selection_origin_manual_focus
    DistillSelectionCandidateOrigin.MANUAL_ADDED -> R.string.distill_selection_origin_manual_added
}

private fun reviewErrorMessage(context: Context, errorCode: String?): String {
    val res = when (errorCode) {
        DistillSelectionErrorCodes.WORK_NOT_FOUND -> R.string.distill_selection_error_work_not_found
        DistillSelectionErrorCodes.SEQ_CONFLICT -> R.string.distill_selection_error_seq_conflict
        DistillSelectionErrorCodes.INVALID_STATE -> R.string.distill_selection_error_invalid_state
        DistillSelectionErrorCodes.CANDIDATE_NOT_FOUND -> R.string.distill_selection_error_candidate_not_found
        DistillSelectionErrorCodes.RANGE_OUTSIDE_ALLOWED -> R.string.distill_selection_error_range_outside_allowed
        DistillSelectionErrorCodes.NO_USABLE_TEXT -> R.string.distill_selection_error_no_usable_text
        DistillSelectionErrorCodes.UNCONFIRMED_STEP_PENDING -> R.string.distill_selection_error_unconfirmed_pending
        DistillErrorCodes.SOURCE_MISMATCH -> R.string.distill_selection_error_seq_conflict
        DistillErrorCodes.SOURCE_UNAVAILABLE -> R.string.distill_selection_preview_source_missing_text
        else -> R.string.distill_selection_error_invalid_state
    }
    return context.getString(res)
}

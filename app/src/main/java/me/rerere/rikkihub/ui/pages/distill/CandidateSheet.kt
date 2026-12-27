package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillAdjustmentEngine
import me.rerere.rikkihub.data.distill.DistillAdoptConflict
import me.rerere.rikkihub.data.distill.DistillAdoptConflictKind
import me.rerere.rikkihub.data.distill.DistillAdoptItemSelection
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillCandidate
import me.rerere.rikkihub.data.distill.DistillCandidateBlockItem
import me.rerere.rikkihub.data.distill.DistillCandidateMatchKind
import me.rerere.rikkihub.data.distill.DistillCandidateStatus
import me.rerere.rikkihub.data.distill.DistillCandidateTextSpanEdit
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.compactSheetTitle

private enum class CandidateCompareTab {
    CANDIDATE,
    CURRENT,
    ORIGINAL,
    DIFF,
}

internal data class CandidateEditableItemState(
    val selected: Boolean,
    val content: String,
    val targetBlockId: String?,
    val createNewBlock: Boolean,
    val newBlockTitle: String,
    val spanEdits: List<DistillCandidateTextSpanEdit> = emptyList(),
    val expandedToWholeBlock: Boolean = false,
)

internal data class CandidateAdoptConflictState(
    val candidateId: String,
    val candidateRevision: Long = 1L,
    val originalSelections: List<DistillAdoptItemSelection>,
    val conflicts: List<DistillAdoptConflict>,
    val adoptedCount: Int,
)

/**
 * Candidate review and selective adoption sheet.
 *
 * Preserves verbatim raw model output, unmatched/unknown headings, duplicate occurrences, extra notes,
 * and missing-block notices. Supports selection-mode span-only editing (with explicit expand-to-block),
 * persisted candidate edits with revision checks, three-way comparison & conflict merge (with reviewed
 * current-value checks so stale force flags never overwrite concurrent edits), continuing AI adjustment
 * from a frozen candidate, discarding, and saving as an independent style.
 */
@Composable
internal fun CandidateReviewSheet(
    candidates: List<DistillCandidate>,
    currentBlocks: List<DistillBlock>,
    busy: Boolean,
    conflictState: CandidateAdoptConflictState?,
    initialCandidateId: String? = null,
    onAdoptItems: (
        candidateId: String,
        candidateRevision: Long,
        selections: List<DistillAdoptItemSelection>,
        forceOverwriteItemIds: Set<String>,
    ) -> Unit,
    onSaveCandidateItemEdit: ((
        candidate: DistillCandidate,
        itemId: String,
        state: CandidateEditableItemState,
        expandToWholeBlock: Boolean,
    ) -> Unit)? = null,
    onContinueAdjustCandidate: ((candidate: DistillCandidate) -> Unit)? = null,
    onTrialCandidate: ((candidateId: String) -> Unit)? = null,
    onDiscardCandidate: (candidateId: String) -> Unit,
    onSaveCandidateAsNewStyle: (
        candidate: DistillCandidate,
        editedBlocks: List<DistillBlock>,
    ) -> Unit,
    onReExtractMissing: (blockIds: Set<String>) -> Unit,
    onDismissConflict: () -> Unit,
    onCopyText: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val openCandidates = remember(candidates) {
        candidates.filter {
            it.status != DistillCandidateStatus.DISCARDED && it.status != DistillCandidateStatus.ADOPTED
        }
    }
    var activeCandidateId by remember(openCandidates, initialCandidateId) {
        mutableStateOf(
            initialCandidateId?.takeIf { id -> openCandidates.any { it.id == id } }
                ?: openCandidates.firstOrNull()?.id,
        )
    }
    val activeCandidate = openCandidates.firstOrNull { it.id == activeCandidateId } ?: openCandidates.firstOrNull()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .navigationBarsPadding()
                .imePadding()
                .testTag("distill_candidate_sheet"),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_candidates),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(36.dp).testTag("distill_candidate_close"),
                ) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), modifier = Modifier.size(18.dp))
                }
            }

            if (openCandidates.size > 1) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    contentPadding = PaddingValues(horizontal = AppSpacing.sm),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    itemsIndexed(openCandidates, key = { _, c -> c.id }) { idx, candidate ->
                        val label = buildString {
                            append("#${idx + 1}")
                            if (!candidate.isCompleteOutput || candidate.status == DistillCandidateStatus.INCOMPLETE) {
                                append(" · ")
                                append(stringResource(R.string.distill_candidate_incomplete_badge))
                            }
                        }
                        CliChoiceChip(
                            label = label,
                            selected = candidate.id == activeCandidate?.id,
                            onClick = { activeCandidateId = candidate.id },
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            if (activeCandidate == null) {
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.distill_candidate_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                CandidateDetailBody(
                    candidate = activeCandidate,
                    currentBlocks = currentBlocks,
                    busy = busy,
                    onAdoptItems = { selections ->
                        onAdoptItems(activeCandidate.id, activeCandidate.revision, selections, emptySet())
                    },
                    onSaveItemEdit = onSaveCandidateItemEdit?.let { cb ->
                        { itemId, st, expand -> cb(activeCandidate, itemId, st, expand) }
                    },
                    onContinueAdjust = onContinueAdjustCandidate?.let { cb ->
                        { cb(activeCandidate) }
                    },
                    onTrial = onTrialCandidate?.let { cb ->
                        { cb(activeCandidate.id) }
                    },
                    onDiscard = { onDiscardCandidate(activeCandidate.id) },
                    onSaveAsNewStyle = { editedBlocks ->
                        onSaveCandidateAsNewStyle(activeCandidate, editedBlocks)
                    },
                    onReExtractMissing = onReExtractMissing,
                    onCopyText = onCopyText,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    if (conflictState != null) {
        val currentById = remember(currentBlocks) { currentBlocks.associateBy { it.id } }
        CandidateAdoptConflictDialog(
            state = conflictState,
            currentById = currentById,
            busy = busy,
            onKeepMine = onDismissConflict,
            onApplyResolved = { mergedByItemId ->
                val conflictByItemId = conflictState.conflicts.associateBy { it.itemId }
                val forceIds = conflictByItemId.keys
                val resolvedSelections = conflictState.originalSelections.map { sel ->
                    val cf = conflictByItemId[sel.itemId]
                    if (cf != null) {
                        sel.copy(
                            overrideContent = mergedByItemId[sel.itemId] ?: cf.candidateContent,
                            overrideSpanEdits = null,
                            expectedCurrentContent = cf.currentContent,
                            expectedCurrentBlockRevision = cf.currentBlockRevision,
                        )
                    } else {
                        sel
                    }
                }
                onAdoptItems(
                    conflictState.candidateId,
                    conflictState.candidateRevision,
                    resolvedSelections,
                    forceIds,
                )
            },
            onSaveCopy = {
                val cand = openCandidates.firstOrNull { it.id == conflictState.candidateId }
                if (cand != null) {
                    val mergedBlocks = buildCopyBlocksFromConflicts(currentBlocks, conflictState)
                    onSaveCandidateAsNewStyle(cand, mergedBlocks)
                }
                onDismissConflict()
            },
            onDismiss = onDismissConflict,
        )
    }
}

@Composable
private fun CandidateDetailBody(
    candidate: DistillCandidate,
    currentBlocks: List<DistillBlock>,
    busy: Boolean,
    onAdoptItems: (List<DistillAdoptItemSelection>) -> Unit,
    onSaveItemEdit: ((itemId: String, state: CandidateEditableItemState, expandToWholeBlock: Boolean) -> Unit)? = null,
    onContinueAdjust: (() -> Unit)? = null,
    onTrial: (() -> Unit)? = null,
    onDiscard: () -> Unit,
    onSaveAsNewStyle: (List<DistillBlock>) -> Unit,
    onReExtractMissing: (Set<String>) -> Unit,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentById = remember(currentBlocks) { currentBlocks.associateBy { it.id } }
    val itemStates = remember(candidate.id, candidate.revision, candidate.updatedAt) {
        mutableStateMapOf<String, CandidateEditableItemState>().apply {
            candidate.items.forEach { item ->
                val cleanMatch = (item.matchKind == DistillCandidateMatchKind.MATCHED ||
                    item.matchKind == DistillCandidateMatchKind.BARE_TEXT) &&
                    item.targetBlockId != null &&
                    !item.adopted &&
                    !item.discarded
                put(
                    item.itemId,
                    CandidateEditableItemState(
                        selected = cleanMatch,
                        content = item.content,
                        targetBlockId = item.targetBlockId,
                        createNewBlock = false,
                        newBlockTitle = item.heading.ifBlank {
                            item.targetBlockId?.let { currentById[it]?.title }.orEmpty()
                        },
                        spanEdits = item.spanEdits,
                        expandedToWholeBlock = item.expandedToWholeBlock,
                    ),
                )
            }
        }
    }
    var rawExpanded by remember(candidate.id) {
        mutableStateOf(candidate.adjustmentMeta?.parsePartial == true || candidate.items.isEmpty())
    }

    fun buildSelectionForItem(item: DistillCandidateBlockItem, st: CandidateEditableItemState): DistillAdoptItemSelection {
        val isSpanMode = st.spanEdits.isNotEmpty() && !st.expandedToWholeBlock
        return DistillAdoptItemSelection(
            itemId = item.itemId,
            targetBlockId = if (st.createNewBlock) null else st.targetBlockId,
            overrideContent = if (isSpanMode) null else st.content,
            overrideTitle = if (st.createNewBlock) st.newBlockTitle.ifBlank { item.heading } else null,
            createNewBlock = st.createNewBlock,
            overrideSpanEdits = if (isSpanMode) st.spanEdits else null,
        )
    }

    val selectedSelections = candidate.items.mapNotNull { item ->
        val st = itemStates[item.itemId] ?: return@mapNotNull null
        if (!st.selected) return@mapNotNull null
        if (st.targetBlockId == null && !st.createNewBlock) return@mapNotNull null
        buildSelectionForItem(item, st)
    }

    val allAdoptableSelections = candidate.items.mapNotNull { item ->
        val st = itemStates[item.itemId] ?: return@mapNotNull null
        if (item.adopted || item.discarded) return@mapNotNull null
        if (item.matchKind == DistillCandidateMatchKind.EXTRA_NOTE && !st.selected) return@mapNotNull null
        if (st.targetBlockId == null && !st.createNewBlock) return@mapNotNull null
        buildSelectionForItem(item, st)
    }

    Column(modifier = modifier.fillMaxWidth()) {
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Status & backup note banner
            item("candidate_note") {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = if (!candidate.isCompleteOutput || candidate.status == DistillCandidateStatus.INCOMPLETE) {
                        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f)
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (!candidate.isCompleteOutput || candidate.status == DistillCandidateStatus.INCOMPLETE) {
                                Icon(
                                    HugeIcons.Alert02,
                                    null,
                                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.size(16.dp),
                                )
                                CandidateChipBadge(
                                    text = stringResource(R.string.distill_candidate_incomplete_badge),
                                    emphasized = true,
                                )
                            } else if (candidate.status == DistillCandidateStatus.PARTIALLY_ADOPTED) {
                                CandidateChipBadge(
                                    text = stringResource(R.string.distill_candidate_partial_badge),
                                    emphasized = true,
                                )
                            }
                            Text(
                                text = stringResource(R.string.distill_candidate_backup_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (candidate.adjustmentMeta?.parsePartial == true) {
                            Text(
                                text = stringResource(R.string.distill_candidate_parse_partial),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        }
                    }
                }
            }

            // Raw model output viewer & copy (always preserved verbatim)
            if (candidate.rawText.isNotEmpty()) {
                item("candidate_raw") {
                    val shape = MaterialTheme.shapes.medium
                    Surface(
                        shape = shape,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth().amoledOutline(shape),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth().padding(10.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { rawExpanded = !rawExpanded },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_candidate_raw_output),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = { onCopyText(candidate.rawText) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    modifier = Modifier.height(28.dp).testTag("distill_candidate_copy_raw"),
                                ) {
                                    Icon(HugeIcons.Copy01, null, modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = stringResource(R.string.distill_candidate_copy_raw),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                                Icon(
                                    imageVector = if (rawExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            if (rawExpanded) {
                                Spacer(Modifier.height(6.dp))
                                SelectionContainer {
                                    Text(
                                        text = candidate.rawText,
                                        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(MaterialTheme.shapes.small)
                                            .background(MaterialTheme.colorScheme.surface)
                                            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.small)
                                            .padding(8.dp)
                                            .testTag("distill_candidate_raw_text"),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Missing blocks notice with explicit user-initiated re-extract entry (never auto-requests!)
            if (candidate.missingBlockIds.isNotEmpty()) {
                item("candidate_missing") {
                    val templateById = remember(candidate.templateSnapshot) {
                        candidate.templateSnapshot?.blocks?.associateBy { it.id }.orEmpty()
                    }
                    val missingTitles = candidate.missingBlockIds.map { id ->
                        currentById[id]?.title?.takeIf { it.isNotBlank() }
                            ?: templateById[id]?.title?.takeIf { it.isNotBlank() }
                            ?: id
                    }
                    Card(modifier = Modifier.fillMaxWidth().testTag("distill_candidate_missing_card")) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    HugeIcons.Alert02,
                                    null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = stringResource(
                                        R.string.distill_candidate_missing_title,
                                        candidate.missingBlockIds.size,
                                    ),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedButton(
                                    onClick = { onReExtractMissing(candidate.missingBlockIds.toSet()) },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("distill_candidate_reextract_missing"),
                                ) {
                                    Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = stringResource(R.string.distill_candidate_reextract_missing),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                            Text(
                                text = missingTitles.joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // Per-item candidate review cards
            items(candidate.items, key = { it.itemId }) { item ->
                val editable = itemStates[item.itemId] ?: CandidateEditableItemState(
                    selected = false,
                    content = item.content,
                    targetBlockId = item.targetBlockId,
                    createNewBlock = false,
                    newBlockTitle = item.heading,
                    spanEdits = item.spanEdits,
                    expandedToWholeBlock = item.expandedToWholeBlock,
                )
                val targetBlock = editable.targetBlockId?.let { currentById[it] }
                CandidateItemCard(
                    item = item,
                    editable = editable,
                    currentTargetBlock = targetBlock,
                    allCurrentBlocks = currentBlocks,
                    busy = busy,
                    onEditableChange = { next -> itemStates[item.itemId] = next },
                    onSaveEdit = onSaveItemEdit?.let { cb ->
                        { expand -> cb(item.itemId, editable, expand) }
                    },
                    onAdoptSingle = {
                        onAdoptItems(listOf(buildSelectionForItem(item, editable)))
                    },
                    onCopyText = onCopyText,
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        // Bottom actions bar
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onDiscard,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    modifier = Modifier.testTag("distill_candidate_discard"),
                ) {
                    Icon(HugeIcons.Delete01, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.distill_candidate_discard))
                }
                if (onTrial != null) {
                    OutlinedButton(
                        onClick = onTrial,
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_candidate_trial"),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_trial_action),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (onContinueAdjust != null) {
                    OutlinedButton(
                        onClick = onContinueAdjust,
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_candidate_continue_adjust"),
                    ) {
                        Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.distill_adjust_continue_candidate),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                OutlinedButton(
                    onClick = {
                        val blocksForNew = buildNewStyleBlocksFromCandidate(
                            currentBlocks = currentBlocks,
                            candidate = candidate,
                            itemStates = itemStates,
                        )
                        onSaveAsNewStyle(blocksForNew)
                    },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f).testTag("distill_candidate_save_new"),
                ) {
                    Text(
                        text = stringResource(R.string.distill_candidate_save_as_new),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = { onAdoptItems(selectedSelections) },
                    enabled = !busy && selectedSelections.isNotEmpty(),
                    modifier = Modifier.weight(1f).testTag("distill_candidate_adopt_selected"),
                ) {
                    Text(
                        text = stringResource(R.string.distill_candidate_adopt_selected, selectedSelections.size),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Button(
                    onClick = { onAdoptItems(allAdoptableSelections) },
                    enabled = !busy && allAdoptableSelections.isNotEmpty(),
                    modifier = Modifier.weight(1f).testTag("distill_candidate_adopt_all"),
                ) {
                    Icon(HugeIcons.Tick01, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.distill_candidate_adopt_all),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun CandidateItemCard(
    item: DistillCandidateBlockItem,
    editable: CandidateEditableItemState,
    currentTargetBlock: DistillBlock?,
    allCurrentBlocks: List<DistillBlock>,
    busy: Boolean,
    onEditableChange: (CandidateEditableItemState) -> Unit,
    onSaveEdit: ((expandToWholeBlock: Boolean) -> Unit)? = null,
    onAdoptSingle: () -> Unit,
    onCopyText: (String) -> Unit,
) {
    val shape = MaterialTheme.shapes.medium
    var compareTab by remember(item.itemId) { mutableStateOf(CandidateCompareTab.CANDIDATE) }
    var assignMenuOpen by remember { mutableStateOf(false) }

    val canAdopt = !item.adopted && (editable.targetBlockId != null || editable.createNewBlock)
    val isUnclassifiedOrNote = item.matchKind == DistillCandidateMatchKind.UNKNOWN_HEADING ||
        item.matchKind == DistillCandidateMatchKind.EXTRA_NOTE

    val headerTitle = when {
        editable.createNewBlock -> editable.newBlockTitle.ifBlank {
            item.heading.ifBlank { stringResource(R.string.distill_candidate_new_block) }
        }
        currentTargetBlock != null -> {
            val fallback = distillBuiltInBlockLabelRes(currentTargetBlock.key)?.let { stringResource(it) }.orEmpty()
            currentTargetBlock.toReadableLabel(fallback)
        }
        item.heading.isNotBlank() -> item.heading
        else -> stringResource(R.string.distill_candidate_extra_note_badge)
    }

    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .amoledOutline(shape)
            .testTag("distill_candidate_item_${item.itemId}"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Card header: checkbox + title + matchKind badge + copy + single adopt
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Checkbox(
                        checked = editable.selected,
                        enabled = !item.adopted && (editable.targetBlockId != null || editable.createNewBlock),
                        onCheckedChange = { checked ->
                            onEditableChange(editable.copy(selected = checked))
                        },
                        modifier = Modifier.size(22.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = headerTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            CandidateMatchKindBadge(item.matchKind, adopted = item.adopted)
                        }
                    }
                    IconButton(
                        onClick = { onCopyText(editable.content) },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(HugeIcons.Copy01, stringResource(R.string.copy), modifier = Modifier.size(15.dp))
                    }
                    if (canAdopt) {
                        TextButton(
                            onClick = onAdoptSingle,
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.height(28.dp).testTag("distill_candidate_adopt_single_${item.itemId}"),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_candidate_adopt_block),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }

            if (isUnclassifiedOrNote) {
                Text(
                    text = stringResource(R.string.distill_candidate_extra_note_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Target block assignment selector (always available so duplicates, unknown headings,
            // and extra notes can be manually routed to any block or turned into a new custom block)
            if (!item.adopted) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box {
                        OutlinedButton(
                            onClick = { assignMenuOpen = true },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("distill_candidate_assign_${item.itemId}"),
                        ) {
                            Text(
                                text = when {
                                    editable.createNewBlock -> stringResource(R.string.distill_candidate_new_block)
                                    currentTargetBlock != null -> "${stringResource(R.string.distill_candidate_assign_block)}: $headerTitle"
                                    else -> stringResource(R.string.distill_candidate_assign_block)
                                },
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        DropdownMenu(
                            expanded = assignMenuOpen,
                            onDismissRequest = { assignMenuOpen = false },
                        ) {
                            allCurrentBlocks.forEach { block ->
                                val fallback = distillBuiltInBlockLabelRes(block.key)?.let { stringResource(it) }.orEmpty()
                                val label = block.toReadableLabel(fallback)
                                DropdownMenuItem(
                                    text = { Text(label) },
                                    trailingIcon = {
                                        if (!editable.createNewBlock && editable.targetBlockId == block.id) {
                                            Icon(HugeIcons.Tick01, null, modifier = Modifier.size(15.dp))
                                        }
                                    },
                                    onClick = {
                                        assignMenuOpen = false
                                        onEditableChange(
                                            editable.copy(
                                                targetBlockId = block.id,
                                                createNewBlock = false,
                                                selected = true,
                                            ),
                                        )
                                    },
                                )
                            }
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_candidate_new_block)) },
                                leadingIcon = { Icon(HugeIcons.Add01, null, modifier = Modifier.size(15.dp)) },
                                onClick = {
                                    assignMenuOpen = false
                                    onEditableChange(
                                        editable.copy(
                                            targetBlockId = null,
                                            createNewBlock = true,
                                            selected = true,
                                        ),
                                    )
                                },
                            )
                        }
                    }

                    if (editable.createNewBlock) {
                        OutlinedTextField(
                            value = editable.newBlockTitle,
                            onValueChange = { onEditableChange(editable.copy(newBlockTitle = it)) },
                            placeholder = { Text(stringResource(R.string.distill_editor_block_title_hint)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            // 3-way comparison + diff switcher
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CliChoiceChip(
                    label = stringResource(R.string.distill_candidate_proposed),
                    selected = compareTab == CandidateCompareTab.CANDIDATE,
                    onClick = { compareTab = CandidateCompareTab.CANDIDATE },
                )
                if (currentTargetBlock != null) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_candidate_current),
                        selected = compareTab == CandidateCompareTab.CURRENT,
                        onClick = { compareTab = CandidateCompareTab.CURRENT },
                    )
                }
                if (item.baseContent != null) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_candidate_original),
                        selected = compareTab == CandidateCompareTab.ORIGINAL,
                        onClick = { compareTab = CandidateCompareTab.ORIGINAL },
                    )
                }
                if (currentTargetBlock != null && currentTargetBlock.content != editable.content) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_version_compare),
                        selected = compareTab == CandidateCompareTab.DIFF,
                        onClick = { compareTab = CandidateCompareTab.DIFF },
                    )
                }
            }

            // Tab body
            val isSelectionSpanMode = editable.spanEdits.isNotEmpty() && !editable.expandedToWholeBlock
            val isDirtyEdit = editable.content != item.content ||
                editable.spanEdits != item.spanEdits ||
                editable.targetBlockId != item.targetBlockId
            when (compareTab) {
                CandidateCompareTab.CANDIDATE -> {
                    if (isSelectionSpanMode) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.distill_candidate_span_edits_title,
                                        editable.spanEdits.size,
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = {
                                        val expanded = editable.copy(expandedToWholeBlock = true)
                                        onEditableChange(expanded)
                                        onSaveEdit?.invoke(true)
                                    },
                                    enabled = !item.adopted && !busy,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    modifier = Modifier.height(26.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.distill_candidate_expand_block),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                            editable.spanEdits.forEachIndexed { idx, span ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.small)
                                        .background(MaterialTheme.colorScheme.surface)
                                        .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.small)
                                        .padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = "#${span.partIndex.takeIf { it > 0 } ?: (idx + 1)}",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                        if (span.replacementText.isEmpty() || span.deleteExplicit) {
                                            CandidateChipBadge(
                                                text = stringResource(R.string.distill_candidate_span_delete_badge),
                                                emphasized = true,
                                            )
                                        }
                                    }
                                    Text(
                                        text = span.quote,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    OutlinedTextField(
                                        value = span.replacementText,
                                        onValueChange = { nextReplacement ->
                                            val updatedSpans = editable.spanEdits.mapIndexed { i, s ->
                                                if (i == idx) {
                                                    s.copy(
                                                        replacementText = nextReplacement,
                                                        deleteExplicit = nextReplacement.isEmpty(),
                                                    )
                                                } else s
                                            }
                                            val recomputed = item.baseContent?.let { base ->
                                                DistillAdjustmentEngine.applySpanEditsDescending(
                                                    base,
                                                    updatedSpans.filter { !it.discarded },
                                                )
                                            } ?: editable.content
                                            onEditableChange(
                                                editable.copy(
                                                    spanEdits = updatedSpans,
                                                    content = recomputed,
                                                ),
                                            )
                                        },
                                        enabled = !item.adopted && !busy,
                                        minLines = 1,
                                        maxLines = 5,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    if (span.reason.isNotBlank()) {
                                        Text(
                                            text = stringResource(R.string.distill_candidate_span_reason, span.reason),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        OutlinedTextField(
                            value = editable.content,
                            onValueChange = { onEditableChange(editable.copy(content = it)) },
                            enabled = !item.adopted && !busy,
                            minLines = 3,
                            maxLines = 12,
                            modifier = Modifier.fillMaxWidth().testTag("distill_candidate_edit_${item.itemId}"),
                        )
                    }
                    if (!item.adopted && onSaveEdit != null && isDirtyEdit) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            OutlinedButton(
                                onClick = { onSaveEdit(false) },
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.testTag("distill_candidate_save_edit_${item.itemId}"),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_candidate_save_edit),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
                CandidateCompareTab.CURRENT -> {
                    ReadOnlyCompareBox(text = currentTargetBlock?.content.orEmpty())
                }
                CandidateCompareTab.ORIGINAL -> {
                    ReadOnlyCompareBox(text = item.baseContent.orEmpty())
                }
                CandidateCompareTab.DIFF -> {
                    val diff = remember(currentTargetBlock?.content, editable.content) {
                        computeLineDiff(currentTargetBlock?.content.orEmpty(), editable.content)
                    }
                    SelectionContainer {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .background(MaterialTheme.colorScheme.surface)
                                .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.small)
                                .padding(8.dp),
                        ) {
                            DiffLinesBlock(lines = diff)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReadOnlyCompareBox(text: String) {
    SelectionContainer {
        Text(
            text = text.ifEmpty { "—" },
            style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surface)
                .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.small)
                .padding(8.dp),
        )
    }
}

@Composable
private fun CandidateMatchKindBadge(
    kind: DistillCandidateMatchKind,
    adopted: Boolean,
) {
    if (adopted) {
        CandidateChipBadge(
            text = stringResource(R.string.distill_candidate_adopted_badge),
            emphasized = true,
        )
        return
    }
    val res = when (kind) {
        DistillCandidateMatchKind.MATCHED -> return
        DistillCandidateMatchKind.BARE_TEXT -> R.string.distill_candidate_bare_badge
        DistillCandidateMatchKind.DUPLICATE -> R.string.distill_candidate_duplicate_badge
        DistillCandidateMatchKind.UNKNOWN_HEADING -> R.string.distill_candidate_unassigned_badge
        DistillCandidateMatchKind.EXTRA_NOTE -> R.string.distill_candidate_extra_note_badge
    }
    CandidateChipBadge(
        text = stringResource(res),
        emphasized = kind == DistillCandidateMatchKind.DUPLICATE || kind == DistillCandidateMatchKind.UNKNOWN_HEADING,
    )
}

@Composable
private fun CandidateChipBadge(
    text: String,
    emphasized: Boolean,
) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = if (emphasized) MaterialTheme.colorScheme.tertiaryContainer
        else MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = if (emphasized) MaterialTheme.colorScheme.onTertiaryContainer
        else MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun CandidateAdoptConflictDialog(
    state: CandidateAdoptConflictState,
    currentById: Map<String, DistillBlock>,
    busy: Boolean,
    onKeepMine: () -> Unit,
    onApplyResolved: (mergedContentByItemId: Map<String, String>) -> Unit,
    onSaveCopy: () -> Unit,
    onDismiss: () -> Unit,
) {
    val mergedDrafts = remember(state) {
        mutableStateMapOf<String, String>().apply {
            state.conflicts.forEach { cf -> put(cf.itemId, cf.candidateContent) }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.distill_candidate_conflict_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_candidate_conflict_desc),
                    style = MaterialTheme.typography.bodySmall,
                )
                state.conflicts.forEach { conflict ->
                    val block = currentById[conflict.targetBlockId]
                    val title = block?.title?.ifBlank {
                        distillBuiltInBlockLabelRes(block.key)?.let { stringResource(it) }.orEmpty()
                    } ?: conflict.targetBlockId
                    val kindHintRes = when (conflict.kind) {
                        DistillAdoptConflictKind.SPAN_MODIFIED -> R.string.distill_candidate_conflict_span_modified
                        DistillAdoptConflictKind.AMBIGUOUS_RELOCATION -> R.string.distill_candidate_conflict_ambiguous
                        DistillAdoptConflictKind.BLOCK_DELETED -> R.string.distill_candidate_conflict_deleted
                        DistillAdoptConflictKind.BLOCK_CLEARED -> R.string.distill_candidate_conflict_cleared
                        DistillAdoptConflictKind.STALE_FORCE_TARGET -> R.string.distill_candidate_conflict_stale_force
                        DistillAdoptConflictKind.CONTENT_DIVERGED -> null
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (kindHintRes != null) {
                            Text(
                                text = stringResource(kindHintRes),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (conflict.spanConflicts.isNotEmpty()) {
                            conflict.spanConflicts.forEach { sc ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.extraSmall)
                                        .background(MaterialTheme.colorScheme.surface)
                                        .padding(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Text(
                                        text = "${stringResource(R.string.distill_candidate_original)}: ${sc.baseQuote}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = "${stringResource(R.string.distill_candidate_current)}: ${sc.currentSnippet.ifEmpty { "—" }}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        text = "${stringResource(R.string.distill_candidate_proposed)}: ${sc.candidateReplacement.ifEmpty { "—" }}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.tertiary,
                                    )
                                }
                            }
                        } else {
                            if (conflict.baseContent != null) {
                                Text(
                                    text = stringResource(R.string.distill_candidate_original),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                ReadOnlyCompareBox(conflict.baseContent)
                            }
                            Text(
                                text = stringResource(R.string.distill_candidate_current),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            ReadOnlyCompareBox(conflict.currentContent)
                            Text(
                                text = stringResource(R.string.distill_candidate_proposed),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                            ReadOnlyCompareBox(conflict.candidateContent)
                        }
                        Text(
                            text = stringResource(R.string.distill_candidate_conflict_merge_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = mergedDrafts[conflict.itemId] ?: conflict.candidateContent,
                            onValueChange = { mergedDrafts[conflict.itemId] = it },
                            enabled = !busy,
                            minLines = 2,
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = onSaveCopy, enabled = !busy) {
                    Text(stringResource(R.string.distill_conflict_save_copy))
                }
                Button(onClick = { onApplyResolved(mergedDrafts.toMap()) }, enabled = !busy) {
                    Text(stringResource(R.string.distill_candidate_conflict_apply_merged))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onKeepMine, enabled = !busy) {
                Text(stringResource(R.string.distill_conflict_keep_mine))
            }
        },
    )
}

private fun buildNewStyleBlocksFromCandidate(
    currentBlocks: List<DistillBlock>,
    candidate: DistillCandidate,
    itemStates: Map<String, CandidateEditableItemState>,
): List<DistillBlock> {
    val result = currentBlocks.map { it.copy() }.toMutableList()
    val indexById = result.withIndex().associate { it.value.id to it.index }.toMutableMap()
    for (item in candidate.items) {
        val st = itemStates[item.itemId] ?: continue
        val include = st.selected ||
            (item.matchKind == DistillCandidateMatchKind.MATCHED || item.matchKind == DistillCandidateMatchKind.BARE_TEXT)
        if (!include) continue
        if (st.createNewBlock) {
            val added = DistillBlock(
                key = null,
                title = st.newBlockTitle.ifBlank { item.heading.ifBlank { "Custom" } },
                content = st.content,
                enabled = true,
                orderIndex = result.size,
            )
            indexById[added.id] = result.size
            result.add(added)
        } else {
            val targetId = st.targetBlockId ?: continue
            val idx = indexById[targetId] ?: continue
            result[idx] = result[idx].copy(content = st.content)
        }
    }
    return result.mapIndexed { idx, block -> block.copy(orderIndex = idx) }
}

private fun buildCopyBlocksFromConflicts(
    currentBlocks: List<DistillBlock>,
    state: CandidateAdoptConflictState,
): List<DistillBlock> {
    val byTarget = state.conflicts.associateBy { it.targetBlockId }
    return currentBlocks.mapIndexed { idx, block ->
        val conflict = byTarget[block.id]
        if (conflict != null) block.copy(content = conflict.candidateContent, orderIndex = idx)
        else block.copy(orderIndex = idx)
    }
}

package me.rerere.rikkihub.ui.pages.distill

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.MoreVertical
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
import me.rerere.rikkihub.data.distill.DistillCandidateConflictException
import me.rerere.rikkihub.data.distill.DistillCandidateMatchKind
import me.rerere.rikkihub.data.distill.DistillCandidateStatus
import me.rerere.rikkihub.data.distill.DistillCandidateTextSpanEdit
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle

private const val CANDIDATE_AUTOSAVE_DEBOUNCE_MS = 650L

internal typealias CandidateItemUpdater = suspend (
    styleId: String,
    candidateId: String,
    itemId: String,
    targetBlockId: String?,
    updateTargetBlockId: Boolean,
    content: String?,
    discarded: Boolean?,
    expectedCandidateRevision: Long?,
    spanEdits: List<DistillCandidateTextSpanEdit>?,
    expandToWholeBlock: Boolean,
) -> DistillCandidate?

/** Writes one edited item back, as spans while the edit is still limited to the selected spans. */
internal suspend fun CandidateItemUpdater.saveItem(
    styleId: String,
    candidateId: String,
    expectedRevision: Long,
    itemId: String,
    state: CandidateEditableItemState,
    expandToWholeBlock: Boolean,
): DistillCandidate? {
    val spanMode = state.spanEdits.isNotEmpty() && !state.expandedToWholeBlock && !expandToWholeBlock
    return this(
        styleId,
        candidateId,
        itemId,
        if (state.createNewBlock) null else state.targetBlockId,
        true,
        if (spanMode) null else state.content,
        null,
        expectedRevision,
        if (spanMode) state.spanEdits else null,
        expandToWholeBlock,
    )
}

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
    val baselineContent: String = content,
    val baselineTargetBlockId: String? = targetBlockId,
    val baselineSpanEdits: List<DistillCandidateTextSpanEdit> = spanEdits,
    val baselineExpandedToWholeBlock: Boolean = expandedToWholeBlock,
    val editSeq: Long = 0L,
    val submittedSeq: Long = 0L,
    val remoteConflict: Boolean = false,
    val remoteRemoved: Boolean = false,
) {
    val isDirty: Boolean
        get() = content != baselineContent ||
            targetBlockId != baselineTargetBlockId ||
            createNewBlock ||
            spanEdits != baselineSpanEdits ||
            expandedToWholeBlock != baselineExpandedToWholeBlock

    private val isSpanMode: Boolean
        get() = spanEdits.isNotEmpty() && !expandedToWholeBlock

    /** Whether [item] already holds exactly this edit; span mode derives its content from the spans. */
    fun matches(item: DistillCandidateBlockItem): Boolean =
        !createNewBlock &&
            item.targetBlockId == targetBlockId &&
            item.spanEdits == spanEdits &&
            item.expandedToWholeBlock == expandedToWholeBlock &&
            (isSpanMode || item.content == content)

    fun isBasedOn(item: DistillCandidateBlockItem): Boolean =
        item.content == baselineContent &&
            item.targetBlockId == baselineTargetBlockId &&
            item.spanEdits == baselineSpanEdits &&
            item.expandedToWholeBlock == baselineExpandedToWholeBlock

    /** Moves the saved baseline to [item] while keeping whatever the user typed since. */
    fun rebasedOn(item: DistillCandidateBlockItem): CandidateEditableItemState = copy(
        content = if (isSpanMode && matches(item)) item.content else content,
        baselineContent = item.content,
        baselineTargetBlockId = item.targetBlockId,
        baselineSpanEdits = item.spanEdits,
        baselineExpandedToWholeBlock = item.expandedToWholeBlock,
        remoteConflict = false,
        remoteRemoved = false,
    )
}

private fun buildCandidateSelection(
    item: DistillCandidateBlockItem,
    st: CandidateEditableItemState,
): DistillAdoptItemSelection {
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

/**
 * Process-memory draft cache so accidental external scrim dismiss or rapid reopening never loses
 * unpersisted per-item edits across any caller of [CandidateReviewSheet].
 */
private object CandidateDraftMemoryCache {
    private const val MAX_CANDIDATES = 32
    private val cache = LinkedHashMap<String, LinkedHashMap<String, CandidateEditableItemState>>()

    @Synchronized
    fun get(candidateId: String, itemId: String): CandidateEditableItemState? = cache[candidateId]?.get(itemId)

    @Synchronized
    fun snapshot(candidateId: String): Map<String, CandidateEditableItemState> =
        cache[candidateId]?.toMap().orEmpty()

    @Synchronized
    fun put(candidateId: String, itemId: String, state: CandidateEditableItemState) {
        if (!state.isDirty) {
            removeItem(candidateId, itemId)
            return
        }
        val bucket = cache.getOrPut(candidateId) { LinkedHashMap() }
        bucket[itemId] = state
        while (cache.size > MAX_CANDIDATES) {
            val eldest = cache.keys.firstOrNull() ?: break
            if (eldest == candidateId) break
            cache.remove(eldest)
        }
    }

    @Synchronized
    fun removeItem(candidateId: String, itemId: String) {
        val bucket = cache[candidateId] ?: return
        bucket.remove(itemId)
        if (bucket.isEmpty()) cache.remove(candidateId)
    }

    @Synchronized
    fun clearCandidate(candidateId: String) {
        cache.remove(candidateId)
    }
}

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
    onSaveCandidateItemEditSilent: (suspend (
        candidateId: String,
        expectedRevision: Long,
        itemId: String,
        state: CandidateEditableItemState,
        expandToWholeBlock: Boolean,
    ) -> DistillCandidate?)? = null,
    flushScope: CoroutineScope? = null,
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
    onNotify: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val openCandidates = remember(candidates) {
        candidates.filter {
            it.status != DistillCandidateStatus.DISCARDED && it.status != DistillCandidateStatus.ADOPTED
        }
    }
    var activeCandidateId by rememberSaveable(initialCandidateId) {
        mutableStateOf(
            initialCandidateId?.takeIf { id -> openCandidates.any { it.id == id } }
                ?: openCandidates.firstOrNull()?.id,
        )
    }
    LaunchedEffect(openCandidates) {
        if (activeCandidateId == null || openCandidates.none { it.id == activeCandidateId }) {
            activeCandidateId = initialCandidateId?.takeIf { id -> openCandidates.any { it.id == id } }
                ?: openCandidates.firstOrNull()?.id
        }
    }
    val activeCandidate = openCandidates.firstOrNull { it.id == activeCandidateId } ?: openCandidates.firstOrNull()
    var showOverflowStrip by remember { mutableStateOf(false) }
    var saveNewStyleTrigger by remember { mutableStateOf<(() -> Unit)?>(null) }

    val notifyUser: (String) -> Unit = remember(onNotify, context) {
        { msg ->
            if (onNotify != null) onNotify(msg)
            else Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        BackHandler(enabled = conflictState != null) {
            onDismissConflict()
        }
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
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (conflictState != null) {
                    IconButton(
                        onClick = onDismissConflict,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            HugeIcons.ArrowLeft01,
                            stringResource(R.string.back),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Text(
                    text = stringResource(
                        if (conflictState != null) R.string.distill_candidate_conflict_title
                        else R.string.distill_candidates,
                    ),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.weight(1f),
                )
                if (conflictState == null && activeCandidate != null) {
                    IconButton(
                        onClick = { showOverflowStrip = !showOverflowStrip },
                        modifier = Modifier.size(36.dp).testTag("distill_candidate_more"),
                    ) {
                        Icon(
                            HugeIcons.MoreVertical,
                            stringResource(R.string.more_options),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(36.dp).testTag("distill_candidate_close"),
                ) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), modifier = Modifier.size(18.dp))
                }
            }

            if (conflictState == null && showOverflowStrip && activeCandidate != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AppSpacing.sm, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = {
                            showOverflowStrip = false
                            saveNewStyleTrigger?.invoke()
                        },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("distill_candidate_save_new"),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_candidate_save_as_new),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                        )
                    }
                    TextButton(
                        onClick = {
                            showOverflowStrip = false
                            CandidateDraftMemoryCache.clearCandidate(activeCandidate.id)
                            onDiscardCandidate(activeCandidate.id)
                        },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("distill_candidate_discard"),
                    ) {
                        Icon(
                            HugeIcons.Delete01,
                            null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.distill_candidate_discard),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                        )
                    }
                }
            }

            if (conflictState == null && openCandidates.size > 1) {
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
                            onClick = {
                                showOverflowStrip = false
                                activeCandidateId = candidate.id
                            },
                        )
                    }
                }
            }

            HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            if (conflictState != null) {
                val currentById = remember(currentBlocks) { currentBlocks.associateBy { it.id } }
                CandidateAdoptConflictContent(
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
                    onSaveCopy = { mergedByItemId ->
                        val cand = openCandidates.firstOrNull { it.id == conflictState.candidateId }
                        if (cand != null) {
                            val mergedBlocks = buildCopyBlocksFromConflicts(currentBlocks, conflictState, mergedByItemId)
                            onSaveCandidateAsNewStyle(cand, mergedBlocks)
                        }
                        onDismissConflict()
                    },
                    modifier = Modifier.weight(1f),
                )
            } else if (activeCandidate == null) {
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
                    flushScope = flushScope,
                    onAdoptItems = { revision, selections ->
                        onAdoptItems(activeCandidate.id, revision, selections, emptySet())
                    },
                    onSaveItemEdit = onSaveCandidateItemEdit?.let { cb ->
                        { rev, itemId, st, expand ->
                            cb(activeCandidate.copy(revision = rev), itemId, st, expand)
                        }
                    },
                    onSaveItemEditSilent = onSaveCandidateItemEditSilent,
                    onContinueAdjust = onContinueAdjustCandidate,
                    onTrial = onTrialCandidate?.let { cb ->
                        { cb(activeCandidate.id) }
                    },
                    onSaveAsNewStyle = { editedBlocks ->
                        onSaveCandidateAsNewStyle(activeCandidate, editedBlocks)
                    },
                    onBindSaveAsNewStyle = { trigger -> saveNewStyleTrigger = trigger },
                    onReExtractMissing = onReExtractMissing,
                    onCopyText = onCopyText,
                    onNotify = notifyUser,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun CandidateDetailBody(
    candidate: DistillCandidate,
    currentBlocks: List<DistillBlock>,
    busy: Boolean,
    flushScope: CoroutineScope?,
    onAdoptItems: (candidateRevision: Long, selections: List<DistillAdoptItemSelection>) -> Unit,
    onSaveItemEdit: ((expectedRevision: Long, itemId: String, state: CandidateEditableItemState, expandToWholeBlock: Boolean) -> Unit)? = null,
    onSaveItemEditSilent: (suspend (candidateId: String, expectedRevision: Long, itemId: String, state: CandidateEditableItemState, expandToWholeBlock: Boolean) -> DistillCandidate?)? = null,
    onContinueAdjust: ((DistillCandidate) -> Unit)? = null,
    onTrial: (() -> Unit)? = null,
    onSaveAsNewStyle: (List<DistillBlock>) -> Unit,
    onBindSaveAsNewStyle: ((() -> Unit)?) -> Unit,
    onReExtractMissing: (Set<String>) -> Unit,
    onCopyText: (String) -> Unit,
    onNotify: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val unnamedBlockLabel = stringResource(R.string.distill_candidate_unnamed_block)
    val selectNoneHint = stringResource(R.string.distill_candidate_select_none_hint)
    val noneAdoptableHint = stringResource(R.string.distill_candidate_none_adoptable_hint)
    val uiScope = rememberCoroutineScope()
    val currentById = remember(currentBlocks) { currentBlocks.associateBy { it.id } }

    // Keyed ONLY by candidate.id: saving one item never resets other items' edits or selections.
    val itemStates = remember(candidate.id) { mutableStateMapOf<String, CandidateEditableItemState>() }
    var orphanedItems by remember(candidate.id) { mutableStateOf<List<DistillCandidateBlockItem>>(emptyList()) }
    var latestServerRevision by remember(candidate.id) { mutableLongStateOf(candidate.revision) }
    var dirtyBump by remember(candidate.id) { mutableLongStateOf(0L) }
    // Last state handed to the repository per item: its echo can arrive after the user has typed further.
    val submittedStates = remember(candidate.id) { HashMap<String, CandidateEditableItemState>() }
    // Edit sequence each item had when this sheet adopted it, to tell our own adoption from a remote one.
    val adoptedSeqs = remember(candidate.id) { HashMap<String, Long>() }

    fun initialStateForItem(item: DistillCandidateBlockItem): CandidateEditableItemState {
        val cleanMatch = (item.matchKind == DistillCandidateMatchKind.MATCHED ||
            item.matchKind == DistillCandidateMatchKind.BARE_TEXT) &&
            item.targetBlockId != null &&
            !item.adopted &&
            !item.discarded
        val cached = CandidateDraftMemoryCache.get(candidate.id, item.itemId)
        if (cached != null && !item.adopted && !item.discarded) {
            return if (cached.matches(item)) {
                CandidateDraftMemoryCache.removeItem(candidate.id, item.itemId)
                cached.rebasedOn(item)
            } else {
                cached.copy(remoteConflict = cached.remoteConflict || !cached.isBasedOn(item))
            }
        }
        return CandidateEditableItemState(
            selected = cleanMatch,
            content = item.content,
            targetBlockId = item.targetBlockId,
            createNewBlock = false,
            newBlockTitle = item.heading.ifBlank {
                item.targetBlockId?.let { currentById[it]?.title }.orEmpty()
            },
            spanEdits = item.spanEdits,
            expandedToWholeBlock = item.expandedToWholeBlock,
            baselineContent = item.content,
            baselineTargetBlockId = item.targetBlockId,
            baselineSpanEdits = item.spanEdits,
            baselineExpandedToWholeBlock = item.expandedToWholeBlock,
        )
    }

    // Reconcile incoming candidate updates cleanly without clobbering untouched dirty items.
    LaunchedEffect(candidate) {
        if (candidate.revision > latestServerRevision) {
            latestServerRevision = candidate.revision
        }
        val incomingById = candidate.items.associateBy { it.itemId }
        candidate.items.forEach { item ->
            val existing = itemStates[item.itemId]
            if (existing == null) {
                itemStates[item.itemId] = initialStateForItem(item)
            } else if (item.adopted && adoptedSeqs[item.itemId] == existing.editSeq) {
                CandidateDraftMemoryCache.removeItem(candidate.id, item.itemId)
                itemStates[item.itemId] = existing.copy(
                    selected = false,
                    createNewBlock = false,
                    baselineContent = existing.content,
                    baselineTargetBlockId = existing.targetBlockId,
                    baselineSpanEdits = existing.spanEdits,
                    baselineExpandedToWholeBlock = existing.expandedToWholeBlock,
                    remoteConflict = false,
                    remoteRemoved = false,
                )
            } else if (item.adopted || item.discarded) {
                if (existing.isDirty) {
                    val preserved = existing.copy(selected = false, remoteRemoved = true)
                    itemStates[item.itemId] = preserved
                    CandidateDraftMemoryCache.put(candidate.id, item.itemId, preserved)
                } else {
                    CandidateDraftMemoryCache.removeItem(candidate.id, item.itemId)
                    itemStates[item.itemId] = existing.copy(
                        selected = false,
                        content = item.content,
                        targetBlockId = item.targetBlockId,
                        spanEdits = item.spanEdits,
                        expandedToWholeBlock = item.expandedToWholeBlock,
                        baselineContent = item.content,
                        baselineTargetBlockId = item.targetBlockId,
                        baselineSpanEdits = item.spanEdits,
                        baselineExpandedToWholeBlock = item.expandedToWholeBlock,
                        remoteConflict = false,
                        remoteRemoved = false,
                    )
                }
            } else if (!existing.isDirty) {
                itemStates[item.itemId] = existing.copy(
                    content = item.content,
                    targetBlockId = item.targetBlockId,
                    spanEdits = item.spanEdits,
                    expandedToWholeBlock = item.expandedToWholeBlock,
                    baselineContent = item.content,
                    baselineTargetBlockId = item.targetBlockId,
                    baselineSpanEdits = item.spanEdits,
                    baselineExpandedToWholeBlock = item.expandedToWholeBlock,
                    remoteConflict = false,
                    remoteRemoved = false,
                )
            } else {
                when {
                    existing.matches(item) || submittedStates[item.itemId]?.matches(item) == true -> {
                        val rebased = existing.rebasedOn(item)
                        itemStates[item.itemId] = rebased
                        CandidateDraftMemoryCache.put(candidate.id, item.itemId, rebased)
                    }
                    !existing.isBasedOn(item) -> {
                        val conflicted = existing.copy(remoteConflict = true)
                        itemStates[item.itemId] = conflicted
                        CandidateDraftMemoryCache.put(candidate.id, item.itemId, conflicted)
                    }
                    // Otherwise server revision changed because another item was saved: keep this dirty item 100% intact.
                }
            }
        }

        // Preserve any dirty items whose IDs disappeared remotely so user edits are never dropped.
        val missingIds = itemStates.keys.filter { it !in incomingById }
        if (missingIds.isNotEmpty()) {
            val newlyOrphaned = ArrayList<DistillCandidateBlockItem>()
            for (id in missingIds) {
                val st = itemStates[id] ?: continue
                if (st.isDirty) {
                    val preserved = st.copy(selected = false, remoteRemoved = true)
                    itemStates[id] = preserved
                    CandidateDraftMemoryCache.put(candidate.id, id, preserved)
                    if (orphanedItems.none { it.itemId == id }) {
                        newlyOrphaned.add(
                            DistillCandidateBlockItem(
                                itemId = id,
                                heading = st.newBlockTitle,
                                content = st.baselineContent,
                                targetBlockId = st.baselineTargetBlockId,
                                matchKind = DistillCandidateMatchKind.UNKNOWN_HEADING,
                                discarded = true,
                            ),
                        )
                    }
                } else {
                    itemStates.remove(id)
                }
            }
            if (newlyOrphaned.isNotEmpty()) {
                orphanedItems = orphanedItems + newlyOrphaned
            }
        }
    }

    val latestSilentSaver by rememberUpdatedState(onSaveItemEditSilent)
    val flushMutex = remember(candidate.id) { Mutex() }

    /**
     * Saves every edited item in turn and returns the newest confirmed candidate, if any item was written.
     * Runs to completion even when a newer keystroke cancels the debounce, so revisions never go stale.
     */
    suspend fun flushDirtyItems(retryFailed: Boolean): DistillCandidate? {
        val saver = latestSilentSaver ?: return null
        var latest: DistillCandidate? = null
        withContext(NonCancellable) {
            flushMutex.withLock {
                val dirtyEntries = itemStates.entries
                    .filter { (_, st) ->
                        st.isDirty &&
                            !st.createNewBlock &&
                            !st.remoteConflict &&
                            !st.remoteRemoved &&
                            (retryFailed || st.editSeq > st.submittedSeq)
                    }
                    .map { it.key to it.value }
                for ((itemId, snapshot) in dirtyEntries) {
                    submittedStates[itemId] = snapshot
                    itemStates[itemId]?.let { cur ->
                        itemStates[itemId] = cur.copy(submittedSeq = snapshot.editSeq)
                    }
                    val expand = snapshot.expandedToWholeBlock && !snapshot.baselineExpandedToWholeBlock
                    try {
                        val updated = try {
                            saver(candidate.id, latestServerRevision, itemId, snapshot, expand)
                        } catch (conflict: DistillCandidateConflictException) {
                            // Another item (or another device) may have moved the revision while this item stayed put.
                            val current = conflict.currentCandidate ?: throw conflict
                            val currentItem = current.items.firstOrNull { it.itemId == itemId } ?: throw conflict
                            when {
                                snapshot.matches(currentItem) -> current
                                current.revision != latestServerRevision && snapshot.isBasedOn(currentItem) ->
                                    saver(candidate.id, current.revision, itemId, snapshot, expand)
                                else -> throw conflict
                            }
                        } ?: continue
                        latest = updated
                        latestServerRevision = updated.revision
                        val serverItem = updated.items.firstOrNull { it.itemId == itemId } ?: continue
                        val currentNow = itemStates[itemId] ?: continue
                        val rebased = currentNow.rebasedOn(serverItem)
                        itemStates[itemId] = rebased
                        CandidateDraftMemoryCache.put(candidate.id, itemId, rebased)
                    } catch (_: DistillCandidateConflictException) {
                        itemStates[itemId]?.let { cur ->
                            val marked = cur.copy(remoteConflict = true)
                            itemStates[itemId] = marked
                            CandidateDraftMemoryCache.put(candidate.id, itemId, marked)
                        }
                    } catch (_: Exception) {
                        // Keep dirty state in memory cache for next retry / manual save.
                    }
                }
            }
        }
        return latest
    }

    fun adoptAfterFlush(itemIds: List<String>) {
        uiScope.launch {
            flushDirtyItems(retryFailed = true)
            val selections = candidate.items.mapNotNull { item ->
                val st = itemStates[item.itemId] ?: return@mapNotNull null
                if (item.itemId !in itemIds || st.remoteRemoved) return@mapNotNull null
                adoptedSeqs[item.itemId] = st.editSeq
                buildCandidateSelection(item, st)
            }
            if (selections.isNotEmpty()) onAdoptItems(latestServerRevision, selections)
        }
    }

    // Debounced auto-save for candidate edits so leaving/dismissing never loses edits.
    LaunchedEffect(candidate.id, dirtyBump) {
        if (dirtyBump == 0L || latestSilentSaver == null) return@LaunchedEffect
        delay(CANDIDATE_AUTOSAVE_DEBOUNCE_MS)
        flushDirtyItems(retryFailed = false)
    }

    // Flush dirty edits when switching candidate tabs or dismissing externally.
    DisposableEffect(candidate.id, flushScope) {
        onDispose {
            itemStates.forEach { (itemId, st) ->
                if (st.isDirty) CandidateDraftMemoryCache.put(candidate.id, itemId, st)
            }
            flushScope?.launch { flushDirtyItems(retryFailed = true) }
        }
    }

    var rawExpanded by remember(candidate.id) {
        mutableStateOf(candidate.adjustmentMeta?.parsePartial == true || candidate.items.isEmpty())
    }

    val displayedItems = remember(candidate.items, orphanedItems) {
        val existingIds = candidate.items.mapTo(HashSet()) { it.itemId }
        candidate.items + orphanedItems.filter { it.itemId !in existingIds }
    }

    val selectedItemIds = candidate.items.mapNotNull { item ->
        val st = itemStates[item.itemId] ?: return@mapNotNull null
        if (!st.selected || st.remoteRemoved) return@mapNotNull null
        if (st.targetBlockId == null && !st.createNewBlock) return@mapNotNull null
        item.itemId
    }

    val allAdoptableItemIds = candidate.items.mapNotNull { item ->
        val st = itemStates[item.itemId] ?: return@mapNotNull null
        if (item.adopted || item.discarded || st.remoteRemoved) return@mapNotNull null
        if (item.matchKind == DistillCandidateMatchKind.EXTRA_NOTE && !st.selected) return@mapNotNull null
        if (st.targetBlockId == null && !st.createNewBlock) return@mapNotNull null
        item.itemId
    }

    val latestSaveAsNew by rememberUpdatedState {
        val blocksForNew = buildNewStyleBlocksFromCandidate(
            currentBlocks = currentBlocks,
            candidateItems = displayedItems,
            itemStates = itemStates,
            unnamedBlockLabel = unnamedBlockLabel,
        )
        onSaveAsNewStyle(blocksForNew)
    }
    DisposableEffect(candidate.id) {
        onBindSaveAsNewStyle { latestSaveAsNew() }
        onDispose { onBindSaveAsNewStyle(null) }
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
                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)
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
                        color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(0.65.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), shape),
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
                                    modifier = Modifier.height(30.dp).testTag("distill_candidate_copy_raw"),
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
                                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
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
                            ?: unnamedBlockLabel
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
            items(displayedItems, key = { it.itemId }) { item ->
                val editable = itemStates[item.itemId] ?: initialStateForItem(item)
                val targetBlock = editable.targetBlockId?.let { currentById[it] }
                CandidateItemCard(
                    item = item,
                    editable = editable,
                    currentTargetBlock = targetBlock,
                    allCurrentBlocks = currentBlocks,
                    busy = busy,
                    onEditableChange = { next ->
                        val isContentChange = next.content != editable.content ||
                            next.targetBlockId != editable.targetBlockId ||
                            next.spanEdits != editable.spanEdits ||
                            next.expandedToWholeBlock != editable.expandedToWholeBlock ||
                            next.createNewBlock != editable.createNewBlock ||
                            next.newBlockTitle != editable.newBlockTitle
                        val stamped = if (isContentChange) {
                            next.copy(editSeq = editable.editSeq + 1L)
                        } else {
                            next
                        }
                        itemStates[item.itemId] = stamped
                        CandidateDraftMemoryCache.put(candidate.id, item.itemId, stamped)
                        if (isContentChange) {
                            dirtyBump++
                        }
                    },
                    onSaveEdit = if (onSaveItemEdit != null) {
                        { expand ->
                            val cur = itemStates[item.itemId] ?: editable
                            val targetState = if (expand) cur.copy(expandedToWholeBlock = true) else cur
                            itemStates[item.itemId] = targetState.copy(submittedSeq = targetState.editSeq)
                            submittedStates[item.itemId] = targetState
                            uiScope.launch {
                                val revision = flushMutex.withLock { latestServerRevision }
                                onSaveItemEdit(revision, item.itemId, targetState, expand)
                            }
                        }
                    } else null,
                    onAdoptSingle = { adoptAfterFlush(listOf(item.itemId)) },
                    onCopyText = onCopyText,
                )
            }
        }

        HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        // Compact 360dp-safe bottom bar (Discard & Save-as-new live in header overflow strip)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (onTrial != null || onContinueAdjust != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onTrial != null) {
                        OutlinedButton(
                            onClick = {
                                uiScope.launch {
                                    flushDirtyItems(retryFailed = true)
                                    onTrial()
                                }
                            },
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f).testTag("distill_candidate_trial"),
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
                            onClick = {
                                uiScope.launch {
                                    onContinueAdjust(flushDirtyItems(retryFailed = true) ?: candidate)
                                }
                            },
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f).testTag("distill_candidate_continue_adjust"),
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
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val canAdoptSelected = selectedItemIds.isNotEmpty()
                val canAdoptAll = allAdoptableItemIds.isNotEmpty()
                FilledTonalButton(
                    onClick = {
                        if (canAdoptSelected) adoptAfterFlush(selectedItemIds)
                        else onNotify(selectNoneHint)
                    },
                    enabled = !busy,
                    modifier = Modifier
                        .weight(1f)
                        .alpha(if (canAdoptSelected) 1f else 0.45f)
                        .testTag("distill_candidate_adopt_selected"),
                ) {
                    Text(
                        text = stringResource(R.string.distill_candidate_adopt_selected, selectedItemIds.size),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Button(
                    onClick = {
                        if (canAdoptAll) adoptAfterFlush(allAdoptableItemIds)
                        else onNotify(noneAdoptableHint)
                    },
                    enabled = !busy,
                    modifier = Modifier
                        .weight(1f)
                        .alpha(if (canAdoptAll) 1f else 0.45f)
                        .testTag("distill_candidate_adopt_all"),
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

@OptIn(ExperimentalLayoutApi::class)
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
    var assignPickerExpanded by remember(item.itemId) { mutableStateOf(false) }

    val canAdopt = !item.adopted && !editable.remoteRemoved && (editable.targetBlockId != null || editable.createNewBlock)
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
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .border(0.65.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), shape)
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
                        enabled = !item.adopted && !editable.remoteRemoved && (editable.targetBlockId != null || editable.createNewBlock),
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

            if (editable.remoteRemoved) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f),
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.distill_candidate_remote_removed_hint),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(8.dp),
                    )
                }
            } else if (editable.remoteConflict) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.75f),
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.distill_candidate_remote_conflict_hint),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }

            if (isUnclassifiedOrNote) {
                Text(
                    text = stringResource(R.string.distill_candidate_extra_note_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Inline expandable target block assignment picker (no DropdownMenu inside ModalBottomSheet!)
            if (!item.adopted && !editable.remoteRemoved) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(
                            onClick = { assignPickerExpanded = !assignPickerExpanded },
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
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                imageVector = if (assignPickerExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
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

                    if (assignPickerExpanded) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            allCurrentBlocks.forEach { block ->
                                val fallback = distillBuiltInBlockLabelRes(block.key)?.let { stringResource(it) }.orEmpty()
                                val label = block.toReadableLabel(fallback)
                                CliChoiceChip(
                                    label = label,
                                    selected = !editable.createNewBlock && editable.targetBlockId == block.id,
                                    onClick = {
                                        assignPickerExpanded = false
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
                            CliChoiceChip(
                                label = "+ ${stringResource(R.string.distill_candidate_new_block)}",
                                selected = editable.createNewBlock,
                                onClick = {
                                    assignPickerExpanded = false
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
                }
            }

            // Comparison switcher: show 3rd "调整前原稿" tab ONLY when baseContent actually differs from current
            val showOriginalBeforeTab = item.baseContent != null && item.baseContent != currentTargetBlock?.content
            LaunchedEffect(showOriginalBeforeTab) {
                if (!showOriginalBeforeTab && compareTab == CandidateCompareTab.ORIGINAL) {
                    compareTab = CandidateCompareTab.CANDIDATE
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CliChoiceChip(
                    label = stringResource(R.string.distill_candidate_tab_suggested),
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
                if (showOriginalBeforeTab) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_candidate_tab_original_before),
                        selected = compareTab == CandidateCompareTab.ORIGINAL,
                        onClick = { compareTab = CandidateCompareTab.ORIGINAL },
                    )
                }
                if (currentTargetBlock != null && currentTargetBlock.content != editable.content) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_candidate_tab_diff),
                        selected = compareTab == CandidateCompareTab.DIFF,
                        onClick = { compareTab = CandidateCompareTab.DIFF },
                    )
                }
            }

            // Tab body
            val isSelectionSpanMode = editable.spanEdits.isNotEmpty() && !editable.expandedToWholeBlock
            val isDirtyEdit = editable.isDirty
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
                                    enabled = !item.adopted && !editable.remoteRemoved && !busy,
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
                                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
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
                                        enabled = !item.adopted && !editable.remoteRemoved && !busy,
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
                    if (!item.adopted && !editable.remoteRemoved && onSaveEdit != null && isDirtyEdit) {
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
                                .background(MaterialTheme.colorScheme.surfaceContainerLow)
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
private fun CandidateAdoptConflictContent(
    state: CandidateAdoptConflictState,
    currentById: Map<String, DistillBlock>,
    busy: Boolean,
    onKeepMine: () -> Unit,
    onApplyResolved: (mergedContentByItemId: Map<String, String>) -> Unit,
    onSaveCopy: (mergedContentByItemId: Map<String, String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val unnamedBlockLabel = stringResource(R.string.distill_candidate_unnamed_block)
    val mergedDrafts = remember(state) {
        mutableStateMapOf<String, String>().apply {
            state.conflicts.forEach { cf -> put(cf.itemId, cf.candidateContent) }
        }
    }
    Column(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_candidate_conflict_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            state.conflicts.forEach { conflict ->
                val block = currentById[conflict.targetBlockId]
                val builtIn = distillBuiltInBlockLabelRes(block?.key)?.let { stringResource(it) }.orEmpty()
                val title = block?.title?.ifBlank { builtIn }?.ifBlank { unnamedBlockLabel } ?: unnamedBlockLabel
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
                        .border(0.65.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), MaterialTheme.shapes.small)
                        .padding(10.dp),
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
                                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                    .padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = "${stringResource(R.string.distill_candidate_tab_original_before)}: ${sc.baseQuote}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = "${stringResource(R.string.distill_candidate_current)}: ${sc.currentSnippet.ifEmpty { "—" }}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    text = "${stringResource(R.string.distill_candidate_tab_suggested)}: ${sc.candidateReplacement.ifEmpty { "—" }}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.tertiary,
                                )
                            }
                        }
                    } else {
                        if (conflict.baseContent != null) {
                            Text(
                                text = stringResource(R.string.distill_candidate_tab_original_before),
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
                            text = stringResource(R.string.distill_candidate_tab_suggested),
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
        HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(
                onClick = { onSaveCopy(mergedDrafts.toMap()) },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.distill_conflict_save_copy))
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = onKeepMine,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.distill_conflict_keep_mine), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Button(
                    onClick = { onApplyResolved(mergedDrafts.toMap()) },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.distill_candidate_conflict_apply_merged), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

private fun buildNewStyleBlocksFromCandidate(
    currentBlocks: List<DistillBlock>,
    candidateItems: List<DistillCandidateBlockItem>,
    itemStates: Map<String, CandidateEditableItemState>,
    unnamedBlockLabel: String,
): List<DistillBlock> {
    val result = currentBlocks.map { it.copy() }.toMutableList()
    val indexById = result.withIndex().associate { it.value.id to it.index }.toMutableMap()
    for (item in candidateItems) {
        val st = itemStates[item.itemId] ?: continue
        val include = st.selected || st.isDirty ||
            (item.matchKind == DistillCandidateMatchKind.MATCHED || item.matchKind == DistillCandidateMatchKind.BARE_TEXT)
        if (!include) continue
        if (st.createNewBlock) {
            val added = DistillBlock(
                key = null,
                title = st.newBlockTitle.ifBlank { item.heading.ifBlank { unnamedBlockLabel } },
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
    mergedByItemId: Map<String, String>,
): List<DistillBlock> {
    val byTarget = state.conflicts.associateBy { it.targetBlockId }
    return currentBlocks.mapIndexed { idx, block ->
        val conflict = byTarget[block.id]
        if (conflict != null) {
            block.copy(content = mergedByItemId[conflict.itemId] ?: conflict.candidateContent, orderIndex = idx)
        }
        else block.copy(orderIndex = idx)
    }
}

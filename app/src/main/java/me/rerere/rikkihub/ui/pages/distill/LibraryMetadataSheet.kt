package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.ImageAdd01
import me.rerere.hugeicons.stroke.ImageRemove01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBlockConflict
import me.rerere.rikkihub.data.distill.DistillFieldConflict
import me.rerere.rikkihub.data.distill.DistillSourceAttribution
import me.rerere.rikkihub.data.distill.DistillSourceConflict
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File

internal const val DISTILL_COVER_ASPECT_RATIO = 3f / 4.25f

/**
 * Vertical cover thumbnail with pre-allocated aspect ratio.
 * Missing or broken files render nothing when [hideWhenMissing] is true so cards never leave empty gaps.
 */
@Composable
internal fun DistillCoverImage(
    coverFile: File?,
    contentDescription: String,
    modifier: Modifier = Modifier,
    hideWhenMissing: Boolean = true,
    aspectRatio: Float? = DISTILL_COVER_ASPECT_RATIO,
) {
    val ratioModifier = if (aspectRatio != null) Modifier.aspectRatio(aspectRatio) else Modifier
    if (coverFile == null) {
        if (!hideWhenMissing) {
            Box(
                modifier = modifier
                    .then(ratioModifier)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .amoledOutline(MaterialTheme.shapes.small),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.distill_meta_cover_none),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 6.dp),
                )
            }
        }
        return
    }
    var failed by remember(coverFile.path, coverFile.lastModified()) { mutableStateOf(false) }
    if (failed && hideWhenMissing) return
    Box(
        modifier = modifier
            .then(ratioModifier)
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .amoledOutline(MaterialTheme.shapes.small),
        contentAlignment = Alignment.Center,
    ) {
        if (!failed) {
            AsyncImage(
                model = coverFile,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                onError = { failed = true },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                text = stringResource(R.string.distill_meta_cover_none),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(6.dp),
            )
        }
    }
}

/**
 * Style metadata and vertical cover editor.
 * Cover picking is delegated to the page-level ActivityResultLauncher via [onPickCover] so sheet
 * dismissal can never cancel a pending system picker result.
 */
@Composable
internal fun LibraryMetadataSheet(
    draft: DistillMetadataDraft,
    resolveCoverFile: (String?) -> File?,
    onDraftChange: (DistillMetadataDraft) -> Unit,
    onPickCover: () -> Unit,
    onRemoveCover: () -> Unit,
    onSave: () -> Unit,
    onKeepMineConflict: () -> Unit,
    onKeepLatestConflict: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val hasUnsavedChanges = draft.name.trim() != draft.originalName ||
        draft.summary.trim() != draft.originalSummary ||
        draft.sourceWork.trim() != draft.originalSourceWork.trim() ||
        draft.author.trim() != draft.originalAuthor.trim() ||
        parseDistillTagsInput(draft.tagsInput) != draft.originalTags ||
        draft.coverId != draft.originalCoverId
    val scope = rememberCoroutineScope()
    val currentDraft by rememberUpdatedState(draft)
    ModalBottomSheet(
        onDismissRequest = {
            when {
                draft.saving || draft.uploadingCover -> scope.launch { sheetState.show() }
                hasUnsavedChanges && !draft.hasConflicts -> {
                    onSave()
                    // The sheet is already hidden here. Show it again if the save fails or conflicts.
                    scope.launch {
                        withTimeoutOrNull(500) { snapshotFlow { currentDraft.saving }.first { it } }
                        snapshotFlow { currentDraft.saving }.first { !it }
                        sheetState.show()
                    }
                }
                else -> onDismiss()
            }
        },
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_meta_title),
                style = MaterialTheme.typography.compactSheetTitle,
            )

            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (draft.hasConflicts) {
                    MetadataConflictCard(
                        conflicts = draft.conflicts,
                        resolveCoverFile = resolveCoverFile,
                        busy = draft.saving || draft.uploadingCover,
                        onKeepMine = onKeepMineConflict,
                        onKeepLatest = onKeepLatestConflict,
                    )
                }

                // Vertical cover preview + pick/replace/remove actions
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val coverFile = remember(draft.coverId) { resolveCoverFile(draft.coverId) }
                    Box(
                        modifier = Modifier.width(68.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        DistillCoverImage(
                            coverFile = coverFile,
                            contentDescription = draft.name.ifBlank { stringResource(R.string.distill_meta_cover) },
                            modifier = Modifier.fillMaxWidth(),
                            hideWhenMissing = false,
                        )
                        if (draft.uploadingCover) {
                            CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                        }
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_meta_cover),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedButton(
                                onClick = onPickCover,
                                enabled = !draft.saving && !draft.uploadingCover,
                                modifier = Modifier.testTag("distill_meta_pick_cover"),
                            ) {
                                Icon(HugeIcons.ImageAdd01, null, modifier = Modifier.size(16.dp))
                                Text(
                                    text = stringResource(
                                        if (draft.coverId == null) R.string.distill_meta_cover_pick
                                        else R.string.distill_meta_cover_replace,
                                    ),
                                    modifier = Modifier.padding(start = 6.dp),
                                )
                            }
                            if (draft.coverId != null) {
                                TextButton(
                                    onClick = onRemoveCover,
                                    enabled = !draft.saving && !draft.uploadingCover,
                                    modifier = Modifier.testTag("distill_meta_remove_cover"),
                                ) {
                                    Icon(HugeIcons.ImageRemove01, null, modifier = Modifier.size(16.dp))
                                    Text(
                                        text = stringResource(R.string.distill_meta_cover_remove),
                                        modifier = Modifier.padding(start = 4.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = draft.name,
                    onValueChange = { onDraftChange(draft.copy(name = it)) },
                    label = { Text(stringResource(R.string.distill_meta_name)) },
                    placeholder = { Text(stringResource(R.string.distill_meta_name_hint)) },
                    singleLine = true,
                    enabled = !draft.saving,
                    modifier = Modifier.fillMaxWidth().testTag("distill_meta_name"),
                )

                OutlinedTextField(
                    value = draft.summary,
                    onValueChange = { onDraftChange(draft.copy(summary = it)) },
                    label = { Text(stringResource(R.string.distill_meta_summary)) },
                    supportingText = { Text(stringResource(R.string.distill_meta_summary_hint)) },
                    minLines = 2,
                    maxLines = 4,
                    enabled = !draft.saving,
                    modifier = Modifier.fillMaxWidth().testTag("distill_meta_summary"),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = draft.sourceWork,
                        onValueChange = { onDraftChange(draft.copy(sourceWork = it)) },
                        label = { Text(stringResource(R.string.distill_meta_source_work)) },
                        singleLine = true,
                        enabled = !draft.saving,
                        modifier = Modifier.weight(1f).testTag("distill_meta_source_work"),
                    )
                    OutlinedTextField(
                        value = draft.author,
                        onValueChange = { onDraftChange(draft.copy(author = it)) },
                        label = { Text(stringResource(R.string.distill_meta_author)) },
                        singleLine = true,
                        enabled = !draft.saving,
                        modifier = Modifier.weight(1f).testTag("distill_meta_author"),
                    )
                }

                OutlinedTextField(
                    value = draft.tagsInput,
                    onValueChange = { onDraftChange(draft.copy(tagsInput = it)) },
                    label = { Text(stringResource(R.string.distill_meta_tags)) },
                    placeholder = { Text(stringResource(R.string.distill_meta_tags_hint)) },
                    singleLine = true,
                    enabled = !draft.saving,
                    modifier = Modifier.fillMaxWidth().testTag("distill_meta_tags"),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = AppSpacing.xs),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onDismiss,
                    enabled = !draft.saving,
                ) {
                    Text(stringResource(R.string.distill_cancel))
                }
                Button(
                    onClick = onSave,
                    enabled = !draft.saving && !draft.uploadingCover,
                    modifier = Modifier.padding(start = 8.dp).testTag("distill_meta_save"),
                ) {
                    Text(
                        stringResource(
                            if (draft.saving) R.string.distill_saving else R.string.distill_save,
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun MetadataConflictCard(
    conflicts: List<DistillFieldConflict>,
    resolveCoverFile: (String?) -> File?,
    busy: Boolean,
    onKeepMine: () -> Unit,
    onKeepLatest: () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_meta_conflict_card"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Alert02,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = stringResource(R.string.distill_conflict_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Text(
                text = stringResource(R.string.distill_conflict_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            conflicts.forEach { conflict ->
                if (conflict.field == "coverId") {
                    CoverConflictRow(
                        conflict = conflict,
                        resolveCoverFile = resolveCoverFile,
                    )
                } else {
                    FieldConflictSummaryRow(
                        label = distillFieldLabel(conflict.field),
                        baseText = formatDistillFieldConflictJson(conflict.field, conflict.baseJson),
                        currentText = formatDistillFieldConflictJson(conflict.field, conflict.currentJson),
                        proposedText = formatDistillFieldConflictJson(conflict.field, conflict.proposedJson),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = onKeepLatest,
                    enabled = !busy,
                    modifier = Modifier.weight(1f).testTag("distill_meta_conflict_keep_latest"),
                ) {
                    Text(
                        text = stringResource(R.string.distill_conflict_keep_latest),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Button(
                    onClick = onKeepMine,
                    enabled = !busy,
                    modifier = Modifier.weight(1f).testTag("distill_meta_conflict_keep_mine"),
                ) {
                    Text(
                        text = stringResource(R.string.distill_conflict_keep_mine),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun CoverConflictRow(
    conflict: DistillFieldConflict,
    resolveCoverFile: (String?) -> File?,
) {
    val baseId = remember(conflict.baseJson) { decodeNullableStringJson(conflict.baseJson) }
    val currentId = remember(conflict.currentJson) { decodeNullableStringJson(conflict.currentJson) }
    val proposedId = remember(conflict.proposedJson) { decodeNullableStringJson(conflict.proposedJson) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = stringResource(R.string.distill_meta_cover),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CoverConflictThumb(
                label = stringResource(R.string.distill_editor_conflict_base),
                coverFile = remember(baseId) { resolveCoverFile(baseId) },
                modifier = Modifier.weight(1f),
            )
            CoverConflictThumb(
                label = stringResource(R.string.distill_editor_conflict_current),
                coverFile = remember(currentId) { resolveCoverFile(currentId) },
                modifier = Modifier.weight(1f),
            )
            CoverConflictThumb(
                label = stringResource(R.string.distill_editor_conflict_proposed),
                coverFile = remember(proposedId) { resolveCoverFile(proposedId) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun CoverConflictThumb(
    label: String,
    coverFile: File?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        DistillCoverImage(
            coverFile = coverFile,
            contentDescription = label,
            modifier = Modifier.width(48.dp),
            hideWhenMissing = false,
        )
    }
}

@Composable
private fun FieldConflictSummaryRow(
    label: String,
    baseText: String,
    currentText: String,
    proposedText: String,
    onCopyText: ((String) -> Unit)? = null,
) {
    val shape = MaterialTheme.shapes.small
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, shape),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
            )
            ConflictValueLine(
                label = stringResource(R.string.distill_editor_conflict_base),
                value = baseText,
                accent = false,
                onCopy = onCopyText,
            )
            ConflictValueLine(
                label = stringResource(R.string.distill_editor_conflict_current),
                value = currentText,
                accent = true,
                onCopy = onCopyText,
            )
            ConflictValueLine(
                label = stringResource(R.string.distill_editor_conflict_proposed),
                value = proposedText,
                accent = true,
                onCopy = onCopyText,
            )
        }
    }
}

@Composable
private fun ConflictValueLine(
    label: String,
    value: String,
    accent: Boolean,
    onCopy: ((String) -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (accent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (onCopy != null && value.isNotEmpty()) {
                TextButton(
                    onClick = { onCopy(value) },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    modifier = Modifier.widthIn(min = 40.dp).heightIn(min = 32.dp),
                ) {
                    Icon(HugeIcons.Copy01, stringResource(R.string.copy), modifier = Modifier.size(14.dp))
                }
            }
        }
        SelectionContainer {
            Text(
                text = value.ifEmpty { "—" },
                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Conflict resolution sheet shown when concurrent first-time draft creation on the same `draftId`
 * detects conflicting fields, source text, or non-mergeable blocks.
 */
@Composable
internal fun DistillCreateConflictSheet(
    conflict: DistillCreateConflict,
    onKeepMine: () -> Unit,
    onKeepLatest: () -> Unit,
    onSaveAsCopy: () -> Unit,
    onCopyText: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.82f)
                .navigationBarsPadding()
                .imePadding()
                .testTag("distill_create_conflict_sheet"),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Alert02,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(19.dp),
                )
                Text(
                    text = stringResource(R.string.distill_conflict_title),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onDismiss,
                    enabled = !conflict.resolving,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), modifier = Modifier.size(18.dp))
                }
            }

            Text(
                text = stringResource(R.string.distill_conflict_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = AppSpacing.sm, vertical = 4.dp),
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(AppSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(conflict.fieldConflicts, key = { "field:${it.field}" }) { fc ->
                    FieldConflictSummaryRow(
                        label = distillFieldLabel(fc.field),
                        baseText = formatDistillFieldConflictJson(fc.field, fc.baseJson),
                        currentText = formatDistillFieldConflictJson(fc.field, fc.currentJson),
                        proposedText = formatDistillFieldConflictJson(fc.field, fc.proposedJson),
                        onCopyText = onCopyText,
                    )
                }
                items(conflict.sourceConflicts, key = { "src:${it.field}" }) { sc: DistillSourceConflict ->
                    FieldConflictSummaryRow(
                        label = distillFieldLabel(sc.field),
                        baseText = sc.baseValue.orEmpty(),
                        currentText = sc.currentValue.orEmpty(),
                        proposedText = sc.proposedValue.orEmpty(),
                        onCopyText = onCopyText,
                    )
                }
                items(conflict.blockConflicts, key = { "blk:${it.blockId}" }) { bc: DistillBlockConflict ->
                    val ref = bc.proposedBlock ?: bc.currentBlock ?: bc.baseBlock
                    val fallback = distillBuiltInBlockLabelRes(ref?.key)?.let { stringResource(it) }.orEmpty()
                    val label = ref?.title?.ifBlank { fallback }
                        ?: stringResource(R.string.distill_candidate_unnamed_block)
                    FieldConflictSummaryRow(
                        label = label,
                        baseText = bc.baseBlock?.let { it.content.ifBlank { it.title } }.orEmpty(),
                        currentText = bc.currentBlock?.let { it.content.ifBlank { it.title } }.orEmpty(),
                        proposedText = bc.proposedBlock?.let { it.content.ifBlank { it.title } }.orEmpty(),
                        onCopyText = onCopyText,
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = onSaveAsCopy,
                    enabled = !conflict.resolving,
                    modifier = Modifier.fillMaxWidth().testTag("distill_create_conflict_save_copy"),
                ) {
                    Text(stringResource(R.string.distill_conflict_save_copy))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = onKeepLatest,
                        enabled = !conflict.resolving,
                        modifier = Modifier.weight(1f).testTag("distill_create_conflict_keep_latest"),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_conflict_keep_latest),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Button(
                        onClick = onKeepMine,
                        enabled = !conflict.resolving,
                        modifier = Modifier.weight(1f).testTag("distill_create_conflict_keep_mine"),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_conflict_keep_mine),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun distillFieldLabel(field: String): String = when (field) {
    "name", "source.title" -> stringResource(R.string.distill_meta_name)
    "summary" -> stringResource(R.string.distill_meta_summary)
    "sourceMeta" -> stringResource(R.string.distill_meta_source_work)
    "tags" -> stringResource(R.string.distill_meta_tags)
    "coverId" -> stringResource(R.string.distill_meta_cover)
    "source.content" -> stringResource(R.string.distill_source_text_label)
    "selection", "source.selection" -> stringResource(R.string.distill_source_scope_label)
    "extractScopeMode" -> stringResource(R.string.distill_source_scope_label)
    "extractTargetMode", "selectedBlockIds" -> stringResource(R.string.distill_source_target_label)
    "templateId", "templateSnapshot" -> stringResource(R.string.distill_source_template_label)
    "outputFormat" -> stringResource(R.string.distill_settings_section_default_format)
    "supplementText" -> stringResource(R.string.distill_source_supplement_label)
    "modelConfig" -> stringResource(R.string.distill_source_model_label)
    else -> stringResource(R.string.distill_meta_field_other)
}

private fun decodeNullableStringJson(raw: String): String? =
    runCatching { JsonInstant.decodeFromString<String?>(raw) }.getOrNull()

private fun formatDistillFieldConflictJson(field: String, raw: String): String = when (field) {
    "name", "summary", "supplementText", "templateId" ->
        runCatching { JsonInstant.decodeFromString<String>(raw) }.getOrDefault(raw)
    "tags", "selectedBlockIds" ->
        runCatching { JsonInstant.decodeFromString<List<String>?>(raw)?.joinToString(", ").orEmpty() }
            .getOrDefault(raw)
    "sourceMeta" ->
        runCatching {
            JsonInstant.decodeFromString<List<DistillSourceAttribution>>(raw)
                .joinToString("; ") { meta ->
                    listOf(meta.workTitle, meta.author).filter { it.isNotBlank() }.joinToString(" · ")
                }
        }.getOrDefault(raw)
    "coverId" -> decodeNullableStringJson(raw).orEmpty()
    else -> raw
}

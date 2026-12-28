package me.rerere.rikkihub.ui.pages.distill

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowTurnBackward
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.data.distill.DistillVersionDetail
import me.rerere.rikkihub.data.distill.DistillVersionKind
import me.rerere.rikkihub.data.distill.DistillVersionSummary
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class VersionSheetPage {
    LIST,
    DETAIL,
    FINALIZE_BLOCKS,
    SAVE_NAMED,
}

/**
 * Single modal bottom sheet for Version History, Finalize / Per-block Finalize / Unfinalize,
 * Block-by-block Diff Comparison, Full or Per-block Restore, and Save as New Style.
 *
 * Uses in-sheet sub-page navigation instead of nested modal sheets so back navigation and
 * touch handling stay flat and predictable on small mobile viewports.
 */
@Composable
internal fun VersionHistorySheet(
    styleDetail: DistillStyleDetail,
    currentBlocks: List<DistillBlock>,
    versions: List<DistillVersionSummary>,
    busy: Boolean,
    loadVersionDetail: suspend (versionId: String) -> DistillVersionDetail?,
    onSaveNamedVersion: (name: String) -> Unit,
    onFinalizeFull: () -> Unit,
    onFinalizeBlocks: (blockIds: List<String>) -> Unit,
    onUnfinalize: () -> Unit,
    onRestoreFull: (versionId: String) -> Unit,
    onRestoreBlocks: (versionId: String, blockIds: List<String>) -> Unit,
    onDuplicateFromVersion: (versionId: String) -> Unit,
    onTrialVersion: ((versionId: String) -> Unit)? = null,
    onCopyText: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var subPage by remember { mutableStateOf(VersionSheetPage.LIST) }
    var selectedVersionId by remember { mutableStateOf<String?>(null) }
    var versionDetail by remember { mutableStateOf<DistillVersionDetail?>(null) }
    var loadingDetail by remember { mutableStateOf(false) }

    LaunchedEffect(selectedVersionId) {
        val id = selectedVersionId
        if (id == null) {
            versionDetail = null
            loadingDetail = false
            return@LaunchedEffect
        }
        loadingDetail = true
        versionDetail = runCatching { loadVersionDetail(id) }.getOrNull()
        loadingDetail = false
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        BackHandler(enabled = subPage != VersionSheetPage.LIST) {
            subPage = VersionSheetPage.LIST
            selectedVersionId = null
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.86f)
                .navigationBarsPadding()
                .imePadding()
                .testTag("distill_version_sheet"),
        ) {
            // Sheet top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (subPage != VersionSheetPage.LIST) {
                    IconButton(
                        onClick = {
                            subPage = VersionSheetPage.LIST
                            selectedVersionId = null
                        },
                        modifier = Modifier.size(36.dp).testTag("distill_version_back"),
                    ) {
                        Icon(
                            HugeIcons.ArrowLeft01,
                            stringResource(R.string.back),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Text(
                    text = when (subPage) {
                        VersionSheetPage.LIST -> stringResource(R.string.distill_versions)
                        VersionSheetPage.FINALIZE_BLOCKS -> stringResource(R.string.distill_version_finalize_blocks)
                        VersionSheetPage.SAVE_NAMED -> stringResource(R.string.distill_version_save_named)
                        VersionSheetPage.DETAIL -> {
                            val summary = versionDetail?.summary
                                ?: versions.firstOrNull { it.id == selectedVersionId }
                            summary?.displayLabel() ?: stringResource(R.string.distill_versions)
                        }
                    },
                    style = MaterialTheme.typography.compactSheetTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (subPage == VersionSheetPage.LIST) {
                    TextButton(
                        onClick = { subPage = VersionSheetPage.SAVE_NAMED },
                        enabled = !busy,
                        modifier = Modifier.testTag("distill_version_save_named"),
                    ) {
                        Icon(HugeIcons.Add01, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.distill_version_save_named))
                    }
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(36.dp).testTag("distill_version_close"),
                ) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), modifier = Modifier.size(18.dp))
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            when (subPage) {
                VersionSheetPage.LIST -> {
                    VersionListContent(
                        styleDetail = styleDetail,
                        versions = versions,
                        busy = busy,
                        onFinalizeFull = onFinalizeFull,
                        onOpenFinalizeBlocks = { subPage = VersionSheetPage.FINALIZE_BLOCKS },
                        onUnfinalize = onUnfinalize,
                        onOpenVersion = { id ->
                            selectedVersionId = id
                            subPage = VersionSheetPage.DETAIL
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                VersionSheetPage.FINALIZE_BLOCKS -> {
                    FinalizeBlocksContent(
                        blocks = currentBlocks,
                        finalizedBlockVersions = styleDetail.finalizedBlockVersions,
                        busy = busy,
                        onConfirm = { pickedIds ->
                            onFinalizeBlocks(pickedIds)
                            subPage = VersionSheetPage.LIST
                        },
                        onCancel = { subPage = VersionSheetPage.LIST },
                        modifier = Modifier.weight(1f),
                    )
                }
                VersionSheetPage.SAVE_NAMED -> {
                    SaveNamedVersionContent(
                        suggestedName = "v${versions.size + 1}",
                        busy = busy,
                        onConfirm = { name ->
                            subPage = VersionSheetPage.LIST
                            onSaveNamedVersion(name)
                        },
                        onCancel = { subPage = VersionSheetPage.LIST },
                        modifier = Modifier.weight(1f),
                    )
                }
                VersionSheetPage.DETAIL -> {
                    VersionDetailCompareContent(
                        detail = versionDetail,
                        loading = loadingDetail,
                        currentBlocks = currentBlocks,
                        busy = busy,
                        onRestoreFull = { id ->
                            onRestoreFull(id)
                            onDismiss()
                        },
                        onRestoreBlocks = { id, blockIds ->
                            onRestoreBlocks(id, blockIds)
                            onDismiss()
                        },
                        onDuplicateFromVersion = { id ->
                            onDuplicateFromVersion(id)
                            onDismiss()
                        },
                        onTrialVersion = onTrialVersion?.let { cb ->
                            { id ->
                                onDismiss()
                                cb(id)
                            }
                        },
                        onCopyText = onCopyText,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun VersionListContent(
    styleDetail: DistillStyleDetail,
    versions: List<DistillVersionSummary>,
    busy: Boolean,
    onFinalizeFull: () -> Unit,
    onOpenFinalizeBlocks: () -> Unit,
    onUnfinalize: () -> Unit,
    onOpenVersion: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasFinalized = styleDetail.finalizedVersionId != null || styleDetail.finalizedBlockVersions.isNotEmpty()

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(AppSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Finalization status card
        item("finalize_card") {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.CheckmarkCircle02,
                            contentDescription = null,
                            tint = if (hasFinalized) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = when {
                                !hasFinalized -> stringResource(R.string.distill_status_draft)
                                styleDetail.hasUnfinalizedChanges -> stringResource(R.string.distill_status_modified)
                                else -> stringResource(R.string.distill_status_finalized)
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        if (styleDetail.finalizedBlockVersions.isNotEmpty()) {
                            VersionBadge(
                                text = stringResource(
                                    R.string.distill_version_finalized_blocks_count,
                                    styleDetail.finalizedBlockVersions.size,
                                ),
                                highlighted = true,
                            )
                        }
                    }

                    Text(
                        text = stringResource(R.string.distill_version_finalize_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Button(
                            onClick = onFinalizeFull,
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f).testTag("distill_version_finalize_full"),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_finalize),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(
                            onClick = onOpenFinalizeBlocks,
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_version_finalize_blocks_btn"),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_version_finalize_blocks),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (hasFinalized) {
                            TextButton(
                                onClick = onUnfinalize,
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("distill_version_unfinalize_btn"),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_unfinalize),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (versions.isEmpty()) {
            item("empty") {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.distill_version_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            items(versions, key = { it.id }) { version ->
                val isCurrentFinal = version.id == styleDetail.finalizedVersionId ||
                    version.id in styleDetail.finalizedBlockVersions.values
                VersionRowCard(
                    version = version,
                    isActiveFinal = isCurrentFinal,
                    onClick = { onOpenVersion(version.id) },
                )
            }
        }
    }
}

@Composable
private fun VersionRowCard(
    version: DistillVersionSummary,
    isActiveFinal: Boolean,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("distill_version_row_${version.id}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = if (isActiveFinal || version.isFinalized) HugeIcons.CheckmarkCircle02 else HugeIcons.TransactionHistory,
                contentDescription = null,
                tint = if (isActiveFinal) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = version.displayLabel(),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    VersionBadge(
                        text = versionKindLabel(version.kind),
                        highlighted = version.kind == DistillVersionKind.FINALIZED,
                    )
                    if (isActiveFinal) {
                        VersionBadge(
                            text = stringResource(R.string.distill_status_finalized),
                            highlighted = true,
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = formatVersionTimestamp(version.createdAt),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!version.finalizedBlockIds.isNullOrEmpty()) {
                        Text(
                            text = stringResource(
                                R.string.distill_version_finalized_blocks_count,
                                version.finalizedBlockIds.size,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
            Text(
                text = stringResource(R.string.distill_version_compare),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        HorizontalDivider(
            thickness = 0.65.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
        )
    }
}

@Composable
private fun FinalizeBlocksContent(
    blocks: List<DistillBlock>,
    finalizedBlockVersions: Map<String, String>,
    busy: Boolean,
    onConfirm: (List<String>) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val picked = remember(blocks) {
        mutableStateListOf<String>().apply {
            val nonEmpty = blocks.filter { it.enabled && it.content.isNotBlank() }.map { it.id }
            addAll(nonEmpty.ifEmpty { blocks.map { it.id } })
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.distill_version_finalize_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = {
                    picked.clear()
                    picked.addAll(blocks.filter { it.enabled }.ifEmpty { blocks }.map { it.id })
                },
            ) {
                Text(stringResource(R.string.distill_multiselect_pick_all))
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = AppSpacing.sm, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(blocks, key = { it.id }) { block ->
                val checked = block.id in picked
                val fallbackLabel = distillBuiltInBlockLabelRes(block.key)?.let { stringResource(it) }.orEmpty()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .clickable {
                            if (checked) picked.remove(block.id) else picked.add(block.id)
                        }
                        .padding(horizontal = 6.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = { next ->
                            if (next && block.id !in picked) picked.add(block.id)
                            else if (!next) picked.remove(block.id)
                        },
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = block.toReadableLabel(fallbackLabel),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!block.enabled) {
                                VersionBadge(
                                    text = stringResource(R.string.distill_editor_disabled_badge),
                                    highlighted = false,
                                )
                            }
                            if (block.id in finalizedBlockVersions) {
                                VersionBadge(
                                    text = stringResource(R.string.distill_status_finalized),
                                    highlighted = true,
                                )
                            }
                        }
                        if (block.content.isNotBlank()) {
                            Text(
                                text = block.content,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onCancel, enabled = !busy) {
                Text(stringResource(R.string.distill_cancel))
            }
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = { onConfirm(picked.toList()) },
                enabled = !busy && picked.isNotEmpty(),
                modifier = Modifier.testTag("distill_version_finalize_blocks_confirm"),
            ) {
                Text(stringResource(R.string.distill_finalize))
            }
        }
    }
}

@Composable
private fun VersionDetailCompareContent(
    detail: DistillVersionDetail?,
    loading: Boolean,
    currentBlocks: List<DistillBlock>,
    busy: Boolean,
    onRestoreFull: (String) -> Unit,
    onRestoreBlocks: (String, List<String>) -> Unit,
    onDuplicateFromVersion: (String) -> Unit,
    onTrialVersion: ((String) -> Unit)? = null,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (loading) {
        Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(modifier = Modifier.size(26.dp))
        }
        return
    }
    if (detail == null) {
        Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(
                text = stringResource(R.string.distill_version_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    val comparisons = remember(detail, currentBlocks) {
        compareStyleBlocks(detail.snapshot.blocks, currentBlocks)
    }
    val selectedRestoreIds = remember(detail.summary.id) {
        mutableStateListOf<String>()
    }

    Column(modifier = modifier.fillMaxWidth()) {
        // Version metadata strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            VersionBadge(
                text = versionKindLabel(detail.summary.kind),
                highlighted = detail.summary.isFinalized,
            )
            Text(
                text = formatVersionTimestamp(detail.summary.createdAt),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            if (onTrialVersion != null) {
                TextButton(
                    onClick = { onTrialVersion(detail.summary.id) },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.height(30.dp).testTag("distill_version_trial"),
                ) {
                    Text(
                        text = stringResource(R.string.distill_trial_action),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            TextButton(
                onClick = { onDuplicateFromVersion(detail.summary.id) },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.height(30.dp).testTag("distill_version_duplicate"),
            ) {
                Icon(HugeIcons.Copy01, null, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.distill_version_duplicate),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }

        // Block-by-block comparison list
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = AppSpacing.sm, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(comparisons, key = { it.blockId }) { comp ->
                val canRestore = comp.historicalBlock != null
                val checked = comp.blockId in selectedRestoreIds
                VersionBlockDiffCard(
                    comparison = comp,
                    canRestore = canRestore,
                    selected = checked,
                    busy = busy,
                    onToggleSelect = { next ->
                        if (next && comp.blockId !in selectedRestoreIds) selectedRestoreIds.add(comp.blockId)
                        else if (!next) selectedRestoreIds.remove(comp.blockId)
                    },
                    onRestoreSingleBlock = {
                        onRestoreBlocks(detail.summary.id, listOf(comp.blockId))
                    },
                    onCopyHistorical = {
                        comp.historicalBlock?.content?.takeIf { it.isNotEmpty() }?.let(onCopyText)
                    },
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selectedRestoreIds.isNotEmpty()) {
                FilledTonalButton(
                    onClick = { onRestoreBlocks(detail.summary.id, selectedRestoreIds.toList()) },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).testTag("distill_version_restore_selected"),
                ) {
                    Text(
                        text = stringResource(R.string.distill_version_restore_selected, selectedRestoreIds.size),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Button(
                onClick = { onRestoreFull(detail.summary.id) },
                enabled = !busy,
                modifier = Modifier.weight(1f).testTag("distill_version_restore_full"),
            ) {
                Icon(HugeIcons.ArrowTurnBackward, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.distill_version_restore_full),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun VersionBlockDiffCard(
    comparison: EditorBlockComparison,
    canRestore: Boolean,
    selected: Boolean,
    busy: Boolean,
    onToggleSelect: (Boolean) -> Unit,
    onRestoreSingleBlock: () -> Unit,
    onCopyHistorical: () -> Unit,
) {
    val shape = MaterialTheme.shapes.medium
    val fallbackLabel = distillBuiltInBlockLabelRes(comparison.key)?.let { stringResource(it) }.orEmpty()
    val displayTitle = comparison.title.ifBlank { fallbackLabel }
    var expanded by remember(comparison.blockId, comparison.status) {
        mutableStateOf(comparison.status != EditorBlockDiffStatus.UNCHANGED)
    }

    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .border(0.65.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), shape)
            .testTag("distill_version_diff_${comparison.blockId}"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (canRestore) {
                        Checkbox(
                            checked = selected,
                            onCheckedChange = onToggleSelect,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { expanded = !expanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = displayTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val statusText = when (comparison.status) {
                            EditorBlockDiffStatus.UNCHANGED -> stringResource(R.string.distill_version_diff_same)
                            EditorBlockDiffStatus.MODIFIED -> stringResource(R.string.distill_status_modified)
                            EditorBlockDiffStatus.ADDED_IN_CURRENT -> stringResource(R.string.distill_version_diff_added)
                            EditorBlockDiffStatus.REMOVED_IN_CURRENT -> stringResource(R.string.distill_version_diff_removed)
                        }
                        VersionBadge(
                            text = statusText,
                            highlighted = comparison.status != EditorBlockDiffStatus.UNCHANGED,
                        )
                    }
                    if (!comparison.historicalBlock?.content.isNullOrEmpty()) {
                        IconButton(
                            onClick = onCopyHistorical,
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(HugeIcons.Copy01, stringResource(R.string.copy), modifier = Modifier.size(15.dp))
                        }
                    }
                    if (canRestore) {
                        TextButton(
                            onClick = onRestoreSingleBlock,
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.height(28.dp).testTag("distill_version_restore_block_${comparison.blockId}"),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_version_restore_block),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }

            if (expanded) {
                SelectionContainer {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .background(MaterialTheme.colorScheme.surface)
                            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.small)
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        when {
                            comparison.lineDiff.isNotEmpty() -> {
                                DiffLinesBlock(lines = comparison.lineDiff)
                            }
                            else -> {
                                val text = comparison.historicalBlock?.content
                                    ?: comparison.currentBlock?.content
                                    ?: ""
                                Text(
                                    text = text.ifEmpty { "—" },
                                    style = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp),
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

@Composable
internal fun DiffLinesBlock(lines: List<EditorDiffLine>) {
    val removeBg = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
    val removeFg = MaterialTheme.colorScheme.onErrorContainer
    val addBg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
    val addFg = MaterialTheme.colorScheme.onPrimaryContainer
    val normalFg = MaterialTheme.colorScheme.onSurfaceVariant

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        lines.forEach { line ->
            val (prefix, bg, fg) = when (line.kind) {
                EditorDiffLineKind.REMOVED -> Triple("- ", removeBg, removeFg)
                EditorDiffLineKind.ADDED -> Triple("+ ", addBg, addFg)
                EditorDiffLineKind.UNCHANGED -> Triple("  ", Color.Transparent, normalFg)
            }
            Text(
                text = prefix + line.text,
                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                color = fg,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(bg, MaterialTheme.shapes.extraSmall)
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
    }
}

@Composable
private fun SaveNamedVersionContent(
    suggestedName: String,
    busy: Boolean,
    onConfirm: (String) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var name by remember(suggestedName) { mutableStateOf(suggestedName) }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(AppSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            placeholder = { Text(stringResource(R.string.distill_version_name_hint)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("distill_version_name_input"),
        )
        Spacer(Modifier.weight(1f))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onCancel,
                enabled = !busy,
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.distill_cancel))
            }
            Button(
                onClick = { onConfirm(name.trim()) },
                enabled = !busy,
                modifier = Modifier.weight(1f).testTag("distill_version_name_confirm"),
            ) {
                Icon(HugeIcons.Tick01, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.distill_save))
            }
        }
    }
}

@Composable
internal fun SaveNamedVersionDialog(
    suggestedName: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember(suggestedName) { mutableStateOf(suggestedName) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = AppSpacing.sm)
                .padding(bottom = AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.distill_version_save_named),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), modifier = Modifier.size(18.dp))
                }
            }
            HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                placeholder = { Text(stringResource(R.string.distill_version_name_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("distill_version_name_input"),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.distill_cancel))
                }
                Button(
                    onClick = { onConfirm(name.trim()) },
                    modifier = Modifier.weight(1f).testTag("distill_version_name_confirm"),
                ) {
                    Icon(HugeIcons.Tick01, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.distill_save))
                }
            }
        }
    }
}

@Composable
private fun VersionBadge(
    text: String,
    highlighted: Boolean,
) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = if (highlighted) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = if (highlighted) MaterialTheme.colorScheme.onPrimaryContainer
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
private fun versionKindLabel(kind: DistillVersionKind): String = stringResource(
    when (kind) {
        DistillVersionKind.MANUAL -> R.string.distill_version_kind_manual
        DistillVersionKind.FINALIZED -> R.string.distill_version_kind_finalized
        DistillVersionKind.BEFORE_ADOPT -> R.string.distill_version_kind_before_adopt
        DistillVersionKind.BEFORE_RESTORE -> R.string.distill_version_kind_before_restore
        DistillVersionKind.INITIAL_EXTRACT -> R.string.distill_version_kind_initial
        DistillVersionKind.AUTO -> R.string.distill_version_kind_auto
    },
)

private fun DistillVersionSummary.displayLabel(): String =
    if (name.isNotBlank()) "v$versionNumber · $name" else "v$versionNumber"

private fun formatVersionTimestamp(millis: Long): String {
    if (millis <= 0L) return ""
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
}

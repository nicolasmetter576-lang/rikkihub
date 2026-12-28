package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Book02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.Lock
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillCandidate
import me.rerere.rikkihub.data.distill.DistillJobBrief
import me.rerere.rikkihub.data.distill.DistillMaterial
import me.rerere.rikkihub.data.distill.DistillMaterialService
import me.rerere.rikkihub.data.distill.DistillMergeDefaults
import me.rerere.rikkihub.data.distill.DistillRepository
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTemplateLoader
import me.rerere.rikkihub.data.distill.DistillTrialService
import me.rerere.rikkihub.data.distill.DistillTrialTask
import me.rerere.rikkihub.data.distill.DistillVersionSummary
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgeSource
import me.rerere.rikkihub.data.distill.ForgeSpan
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

internal data class ForgeLoadedStyleData(
    val detail: DistillStyleDetail? = null,
    val versions: List<DistillVersionSummary> = emptyList(),
    val candidates: List<DistillCandidate> = emptyList(),
    val materials: List<DistillMaterial> = emptyList(),
    val jobs: List<DistillJobBrief> = emptyList(),
    val resolvedBlocks: List<DistillBlock> = emptyList(),
    val loading: Boolean = false,
)

@Composable
internal fun rememberForgeStyleData(
    source: ForgeSource?,
    loadExtra: Boolean = false,
): ForgeLoadedStyleData {
    val repository = koinInject<DistillRepository>()
    val materialService = koinInject<DistillMaterialService>()
    var data by remember(source?.styleId, source?.versionId, source?.candidateId, loadExtra) {
        mutableStateOf(ForgeLoadedStyleData(loading = !source?.styleId.isNullOrBlank()))
    }
    LaunchedEffect(source?.styleId, source?.versionId, source?.candidateId, loadExtra) {
        val styleId = source?.styleId.orEmpty()
        if (styleId.isBlank()) {
            data = ForgeLoadedStyleData()
            return@LaunchedEffect
        }
        data = data.copy(loading = true)
        try {
            val detail = runCatching { repository.getStyleDetail(styleId, includeSourceText = false) }.getOrNull()
            val versions = if (loadExtra) runCatching { repository.listVersions(styleId) }.getOrDefault(emptyList()) else emptyList()
            val candidates = if (loadExtra) runCatching { repository.listCandidates(styleId) }.getOrDefault(emptyList()) else emptyList()
            val materials = if (loadExtra) runCatching { materialService.list(styleId) }.getOrDefault(emptyList()) else emptyList()
            val jobs = if (loadExtra) runCatching { repository.listJobsForStyle(styleId) }.getOrDefault(emptyList()) else emptyList()
            val resolvedBlocks = when {
                !source?.versionId.isNullOrBlank() -> {
                    runCatching { repository.getVersionDetail(source!!.versionId!!)?.snapshot?.blocks }.getOrNull()
                        ?: detail?.blocks.orEmpty()
                }

                !source?.candidateId.isNullOrBlank() -> {
                    val cand = runCatching { repository.getCandidate(source!!.candidateId!!) }.getOrNull()
                    if (cand != null && cand.items.isNotEmpty()) {
                        cand.items.mapIndexed { idx, item ->
                            DistillBlock(
                                id = item.targetBlockId ?: item.itemId,
                                key = item.key,
                                title = item.heading,
                                content = item.content,
                                enabled = !item.discarded,
                                orderIndex = idx,
                            )
                        }
                    } else {
                        detail?.blocks.orEmpty()
                    }
                }

                else -> detail?.blocks.orEmpty()
            }
            data = ForgeLoadedStyleData(
                detail = detail,
                versions = versions,
                candidates = candidates,
                materials = materials,
                jobs = jobs,
                resolvedBlocks = resolvedBlocks,
                loading = false,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            data = data.copy(loading = false)
        }
    }
    return data
}

/**
 * Single- or multi-source material manager used across all style-based methods.
 * Supports picking styles (with version/candidate/block/span scope), external prose,
 * prompts, pasted text, and imported books/extract jobs.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeSourcesSection(
    title: String,
    sources: List<ForgeSource>,
    styles: List<DistillStyleSummary>,
    allowMultiple: Boolean,
    allowProse: Boolean = false,
    allowPrompt: Boolean = false,
    allowText: Boolean = false,
    allowBookMaterial: Boolean = false,
    showPrimaryBadge: Boolean = false,
    showSourceNumber: Boolean = false,
    showJobPicker: Boolean = false,
    onSourcesChange: (List<ForgeSource>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    var stylePickerOpen by remember { mutableStateOf(false) }
    var textEditorKind by remember { mutableStateOf<String?>(null) }
    var expandedIndex by remember { mutableStateOf<Int?>(null) }

    ForgeSectionCard(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (sources.isNotEmpty() && allowMultiple) {
                Text(
                    text = "${sources.size}",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }

        if (sources.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                sources.forEachIndexed { index, source ->
                    ForgeSourceRow(
                        index = index,
                        source = source,
                        styles = styles,
                        isPrimary = showPrimaryBadge && index == 0,
                        canSetPrimary = allowMultiple && showPrimaryBadge && index > 0,
                        showSourceNumber = showSourceNumber,
                        showBookPicker = allowBookMaterial && source.kind == "style",
                        showJobPicker = showJobPicker && source.kind == "style",
                        expanded = expandedIndex == index,
                        onToggleExpand = {
                            expandedIndex = if (expandedIndex == index) null else index
                        },
                        onSetPrimary = {
                            val reordered = buildList {
                                add(source)
                                sources.forEachIndexed { idx, item -> if (idx != index) add(item) }
                            }
                            expandedIndex = 0
                            onSourcesChange(reordered)
                        },
                        onUpdate = { updated ->
                            onSourcesChange(sources.mapIndexed { idx, item -> if (idx == index) updated else item })
                        },
                        onRemove = {
                            if (expandedIndex == index) expandedIndex = null
                            onSourcesChange(sources.filterIndexed { idx, _ -> idx != index })
                        },
                    )
                }
            }
        }

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box {
                OutlinedButton(
                    onClick = { stylePickerOpen = true },
                    enabled = styles.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Icon(HugeIcons.Add01, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.forge_work_pick_style),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                DropdownMenu(
                    expanded = stylePickerOpen,
                    onDismissRequest = { stylePickerOpen = false },
                ) {
                    styles.forEach { summary ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = summary.name.ifBlank { stringResource(R.string.forge_work_unnamed_style) },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            onClick = {
                                stylePickerOpen = false
                                val next = ForgeSource(
                                    styleId = summary.id,
                                    revision = summary.revision,
                                    kind = "style",
                                    name = summary.name,
                                )
                                val updated = if (allowMultiple) sources + next else listOf(next)
                                onSourcesChange(updated)
                            },
                        )
                    }
                }
            }

            if (allowProse) {
                OutlinedButton(
                    onClick = { textEditorKind = "prose" },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Icon(HugeIcons.Book02, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.forge_work_add_prose), style = MaterialTheme.typography.labelMedium)
                }
                ForgeBookPicker { source ->
                    onSourcesChange(if (allowMultiple) sources + source else listOf(source))
                }
            }
            if (allowPrompt) {
                OutlinedButton(
                    onClick = { textEditorKind = "prompt" },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.forge_work_add_prompt), style = MaterialTheme.typography.labelMedium)
                }
            }
            if (allowText) {
                OutlinedButton(
                    onClick = { textEditorKind = "text" },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(stringResource(R.string.forge_work_add_text), style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        if (styles.isEmpty() && sources.isEmpty()) {
            Text(
                text = stringResource(R.string.forge_work_no_styles_hint),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
    }

    textEditorKind?.let { kind ->
        ForgeAddTextSourceDialog(
            kind = kind,
            onDismiss = { textEditorKind = null },
            onConfirm = { name, body ->
                val created = ForgeSource(
                    kind = kind,
                    name = name.trim(),
                    text = body,
                )
                val updated = if (allowMultiple) sources + created else listOf(created)
                onSourcesChange(updated)
                textEditorKind = null
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeSourceRow(
    index: Int,
    source: ForgeSource,
    styles: List<DistillStyleSummary>,
    isPrimary: Boolean,
    canSetPrimary: Boolean,
    showSourceNumber: Boolean,
    showBookPicker: Boolean,
    showJobPicker: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onSetPrimary: () -> Unit,
    onUpdate: (ForgeSource) -> Unit,
    onRemove: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val displayName = forgeSourceDisplayName(source, styles)
    val styleData = rememberForgeStyleData(source.takeIf { it.kind == "style" }, loadExtra = expanded)

    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = colors.surface,
        border = BorderStroke(
            width = if (expanded) 0.8.dp else 0.5.dp,
            color = if (expanded) colors.primary.copy(alpha = 0.5f) else colors.outlineVariant.copy(alpha = 0.6f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 9.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.extraSmall)
                    .clickable(onClick = onToggleExpand)
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (showSourceNumber) {
                    CompactInlineTag(
                        text = stringResource(R.string.forge_work_source_index, index + 1),
                        containerColor = colors.secondaryContainer,
                        contentColor = colors.onSecondaryContainer,
                    )
                }
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (isPrimary) {
                    CompactInlineTag(
                        text = stringResource(R.string.forge_work_primary_badge),
                        containerColor = colors.primaryContainer,
                        contentColor = colors.onPrimaryContainer,
                    )
                }
                if (!source.stepId.isNullOrBlank()) {
                    CompactInlineTag(
                        text = stringResource(R.string.forge_work_from_compare_badge),
                        containerColor = colors.tertiaryContainer,
                        contentColor = colors.onTertiaryContainer,
                    )
                }
                CompactInlineTag(
                    text = when (source.kind) {
                        "prose" -> stringResource(R.string.forge_work_kind_prose)
                        "prompt" -> stringResource(R.string.forge_work_kind_prompt)
                        "text" -> stringResource(R.string.forge_work_kind_text)
                        else -> stringResource(R.string.forge_work_kind_style)
                    },
                    containerColor = colors.surfaceContainerHighest,
                    contentColor = colors.onSurfaceVariant,
                )
                Icon(
                    imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = colors.onSurfaceVariant,
                )
            }

            // Compact subtitle describing version/blocks/ranges when collapsed
            val snapshotHint = when {
                source.kind == "style" && !source.versionId.isNullOrBlank() ->
                    stringResource(R.string.forge_work_snapshot_version) + " · "

                source.kind == "style" && !source.candidateId.isNullOrBlank() ->
                    stringResource(R.string.forge_work_snapshot_candidate) + " · "

                else -> ""
            }
            val scopeLabel = when {
                source.kind == "style" && source.blockIds != null ->
                    snapshotHint + stringResource(R.string.forge_work_blocks_selected, source.blockIds.size)

                source.kind == "style" ->
                    snapshotHint + stringResource(R.string.forge_work_blocks_all)

                source.text.isNotBlank() ->
                    source.text.lineSequence().firstOrNull()?.take(60).orEmpty()

                else -> ""
            }
            if (!expanded && scopeLabel.isNotBlank()) {
                Text(
                    text = scopeLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (expanded) {
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
                if (source.kind == "style") {
                    if (styleData.loading) {
                        Text(
                            text = stringResource(R.string.forge_work_loading),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    } else {
                        // Snapshot picker: Current / Versions / Candidates
                        if (styleData.versions.isNotEmpty() || styleData.candidates.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                CliChoiceChip(
                                    label = stringResource(R.string.forge_work_snapshot_current),
                                    selected = source.versionId == null && source.candidateId == null,
                                    onClick = {
                                        onUpdate(
                                            source.copy(
                                                revision = styleData.detail?.revision ?: source.revision,
                                                versionId = null,
                                                candidateId = null,
                                            ),
                                        )
                                    },
                                )
                                styleData.versions.take(8).forEach { ver ->
                                    val suffix = if (ver.isFinalized) {
                                        stringResource(R.string.forge_work_version_finalized)
                                    } else {
                                        ver.name
                                    }
                                    CliChoiceChip(
                                        label = stringResource(R.string.forge_work_version_item, ver.versionNumber, suffix).trim(),
                                        selected = source.versionId == ver.id,
                                        onClick = {
                                            onUpdate(source.copy(versionId = ver.id, candidateId = null))
                                        },
                                    )
                                }
                                styleData.candidates.take(6).forEach { cand ->
                                    CliChoiceChip(
                                        label = stringResource(R.string.forge_work_candidate_item, cand.attempt),
                                        selected = source.candidateId == cand.id,
                                        onClick = {
                                            onUpdate(source.copy(versionId = null, candidateId = cand.id))
                                        },
                                    )
                                }
                            }
                        }

                        // Block selector
                        val blocks = styleData.resolvedBlocks
                        if (blocks.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.forge_work_select_blocks),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                CliChoiceChip(
                                    label = stringResource(R.string.forge_work_blocks_all),
                                    selected = source.blockIds == null,
                                    onClick = { onUpdate(source.copy(blockIds = null)) },
                                )
                                blocks.forEach { block ->
                                    val selectedIds = source.blockIds
                                    val isChecked = selectedIds != null && block.id in selectedIds
                                    CliChoiceChip(
                                        label = block.title.ifBlank { block.key ?: block.id.take(6) },
                                        selected = isChecked,
                                        onClick = {
                                            val current = selectedIds ?: blocks.filter { it.enabled }.map { it.id }
                                            val next = if (block.id in current) {
                                                current - block.id
                                            } else {
                                                current + block.id
                                            }
                                            onUpdate(source.copy(blockIds = next.ifEmpty { null }))
                                        },
                                    )
                                }
                            }

                            // Optional span range picker inside a block
                            ForgeSourceSpanPicker(
                                blocks = blocks,
                                ranges = source.ranges,
                                onRangesChange = { nextRanges -> onUpdate(source.copy(ranges = nextRanges)) },
                            )
                        }

                        // Optional book material / job picker (for extract / blend)
                        if (showBookPicker) {
                            Text(
                                text = stringResource(R.string.forge_work_material_pick),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                            )
                            if (styleData.materials.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.forge_work_material_none),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            } else {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    CliChoiceChip(
                                        label = stringResource(R.string.forge_work_none),
                                        selected = source.materialId == null,
                                        onClick = { onUpdate(source.copy(materialId = null)) },
                                    )
                                    styleData.materials.forEach { mat ->
                                        CliChoiceChip(
                                            label = mat.title.ifBlank { mat.fileName },
                                            selected = source.materialId == mat.id,
                                            onClick = { onUpdate(source.copy(materialId = mat.id)) },
                                        )
                                    }
                                }
                            }
                        }

                        if (showJobPicker && styleData.jobs.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.forge_work_job_pick),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                CliChoiceChip(
                                    label = stringResource(R.string.forge_work_none),
                                    selected = source.jobId == null,
                                    onClick = { onUpdate(source.copy(jobId = null)) },
                                )
                                styleData.jobs.take(8).forEach { job ->
                                    CliChoiceChip(
                                        label = "#${job.attempt} · ${job.jobId.take(6)}",
                                        selected = source.jobId == job.jobId,
                                        onClick = { onUpdate(source.copy(jobId = job.jobId)) },
                                    )
                                }
                            }
                        }
                    }
                } else {
                    // Inline editor for prose / prompt / text sources
                    OutlinedTextField(
                        value = source.name,
                        onValueChange = { onUpdate(source.copy(name = it)) },
                        placeholder = { Text(stringResource(R.string.forge_work_source_name_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = source.text,
                        onValueChange = { onUpdate(source.copy(text = it)) },
                        placeholder = {
                            Text(
                                stringResource(
                                    when (source.kind) {
                                        "prose" -> R.string.forge_work_prose_hint
                                        "prompt" -> R.string.forge_work_prompt_hint
                                        else -> R.string.forge_work_text_hint
                                    },
                                ),
                            )
                        },
                        minLines = 3,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                // Bottom row actions
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (canSetPrimary) {
                        TextButton(
                            onClick = onSetPrimary,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.forge_work_set_primary),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    } else {
                        Spacer(Modifier.width(1.dp))
                    }
                    TextButton(
                        onClick = onRemove,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Icon(HugeIcons.Delete01, null, tint = colors.error, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.forge_work_remove),
                            color = colors.error,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeSourceSpanPicker(
    blocks: List<DistillBlock>,
    ranges: List<ForgeSpan>,
    onRangesChange: (List<ForgeSpan>) -> Unit,
) {
    var open by remember { mutableStateOf(ranges.isNotEmpty()) }
    var activeBlockId by remember(blocks) { mutableStateOf(blocks.firstOrNull()?.id) }
    val activeBlock = blocks.firstOrNull { it.id == activeBlockId } ?: blocks.firstOrNull()
    val colors = MaterialTheme.colorScheme

    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        TextButton(
            onClick = { open = !open },
            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp),
        ) {
            Text(
                text = stringResource(R.string.forge_work_block_ranges, ranges.size),
                style = MaterialTheme.typography.labelMedium,
            )
        }
        if (open && activeBlock != null) {
            if (blocks.size > 1) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    blocks.forEach { block ->
                        CliChoiceChip(
                            label = block.title.ifBlank { block.key ?: block.id.take(6) },
                            selected = block.id == activeBlock.id,
                            onClick = { activeBlockId = block.id },
                        )
                    }
                }
            }
            ForgeSpanSelectorBox(
                text = activeBlock.content,
                spans = ranges.filter { it.blockId == activeBlock.id },
                actionButtons = { start, end, quote, clearSelection ->
                    FilledTonalButton(
                        onClick = {
                            val next = ForgeSpan(
                                blockId = activeBlock.id,
                                start = start,
                                end = end,
                                quote = quote,
                                kind = "keep",
                            )
                            onRangesChange(ranges + next)
                            clearSelection()
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.forge_work_add_excerpt_span),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                },
            )
            if (ranges.isNotEmpty()) {
                ForgeSpanChipList(
                    spans = ranges,
                    onRemove = { idx -> onRangesChange(ranges.filterIndexed { i, _ -> i != idx }) },
                )
            }
        }
    }
}

@Composable
private fun ForgeAddTextSourceDialog(
    kind: String,
    onDismiss: () -> Unit,
    onConfirm: (name: String, text: String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    val titleRes = when (kind) {
        "prose" -> R.string.forge_work_add_prose
        "prompt" -> R.string.forge_work_add_prompt
        else -> R.string.forge_work_add_text
    }
    val hintRes = when (kind) {
        "prose" -> R.string.forge_work_prose_hint
        "prompt" -> R.string.forge_work_prompt_hint
        else -> R.string.forge_work_text_hint
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(titleRes)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    placeholder = { Text(stringResource(R.string.forge_work_source_name_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text(stringResource(hintRes)) },
                    minLines = 4,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(name, text) },
                enabled = text.isNotBlank(),
            ) {
                Text(stringResource(R.string.forge_work_add))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.forge_work_cancel))
            }
        },
    )
}

/**
 * Collapsible locks & pre-marking section for `blend`, `condense`, `generalize`, `branch`, `feedback`, `temper`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeMarksSection(
    title: String,
    source: ForgeSource?,
    marks: List<ForgeSpan>,
    allowedKinds: List<String>,
    onMarksChange: (List<ForgeSpan>) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (source == null && marks.isEmpty()) return
    val styleData = rememberForgeStyleData(source?.takeIf { it.kind == "style" }, loadExtra = false)
    val blocks = styleData.resolvedBlocks
    var activeBlockId by remember(blocks) { mutableStateOf(blocks.firstOrNull()?.id) }
    val activeBlock = blocks.firstOrNull { it.id == activeBlockId } ?: blocks.firstOrNull()

    ForgeCollapsibleSection(
        title = title,
        summary = if (marks.isNotEmpty()) stringResource(R.string.forge_work_marks_count, marks.size) else null,
        defaultExpanded = false,
        modifier = modifier,
    ) {
        if (marks.isNotEmpty()) {
            ForgeSpanChipList(
                spans = marks,
                onRemove = { idx -> onMarksChange(marks.filterIndexed { i, _ -> i != idx }) },
            )
        }
        if (activeBlock != null) {
            if (blocks.size > 1) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    blocks.forEach { block ->
                        CliChoiceChip(
                            label = block.title.ifBlank { block.key ?: block.id.take(6) },
                            selected = block.id == activeBlock.id,
                            onClick = { activeBlockId = block.id },
                        )
                    }
                }
            }

            if ("lock" in allowedKinds && activeBlock.content.isNotBlank()) {
                val wholeLocked = marks.any {
                    it.kind == "lock" && it.blockId == activeBlock.id &&
                        it.start == 0 && it.end == activeBlock.content.length
                }
                OutlinedButton(
                    onClick = {
                        if (wholeLocked) {
                            onMarksChange(
                                marks.filterNot {
                                    it.kind == "lock" && it.blockId == activeBlock.id &&
                                        it.start == 0 && it.end == activeBlock.content.length
                                },
                            )
                        } else {
                            onMarksChange(
                                marks + ForgeSpan(
                                    blockId = activeBlock.id,
                                    start = 0,
                                    end = activeBlock.content.length,
                                    quote = activeBlock.content,
                                    kind = "lock",
                                ),
                            )
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Icon(HugeIcons.Lock, null, modifier = Modifier.size(13.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.forge_work_mark_lock_block),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            ForgeSpanSelectorBox(
                text = activeBlock.content,
                spans = marks.filter { it.blockId == activeBlock.id },
                actionButtons = { start, end, quote, clearSelection ->
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        allowedKinds.forEach { kind ->
                            val labelRes = when (kind) {
                                "lock" -> R.string.forge_work_mark_lock
                                "delete" -> R.string.forge_work_mark_delete
                                "keep" -> R.string.forge_work_mark_keep
                                else -> R.string.forge_work_mark_comment
                            }
                            FilledTonalButton(
                                onClick = {
                                    onMarksChange(
                                        marks + ForgeSpan(
                                            blockId = activeBlock.id,
                                            start = start,
                                            end = end,
                                            quote = quote,
                                            kind = kind,
                                        ),
                                    )
                                    clearSelection()
                                },
                                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                            ) {
                                Text(stringResource(labelRes), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                },
            )
        }
    }
}

@Composable
internal fun ForgeSpanSelectorBox(
    text: String,
    spans: List<ForgeSpan>,
    actionButtons: @Composable (start: Int, end: Int, quote: String, clearSelection: () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    var tfv by remember(text) { mutableStateOf(TextFieldValue(text = text, selection = TextRange.Zero)) }
    val lockBg = colors.primaryContainer.copy(alpha = 0.6f)
    val delBg = colors.errorContainer.copy(alpha = 0.6f)
    val keepBg = colors.secondaryContainer.copy(alpha = 0.6f)
    val commentBg = colors.tertiaryContainer.copy(alpha = 0.6f)

    val visualTransformation = remember(text, spans, lockBg, delBg, keepBg, commentBg) {
        VisualTransformation { incoming ->
            if (spans.isEmpty() || incoming.text != text) {
                TransformedText(incoming, OffsetMapping.Identity)
            } else {
                val annotated = buildAnnotatedString {
                    append(incoming.text)
                    spans.forEach { span ->
                        val s = span.start.coerceIn(0, incoming.text.length)
                        val e = span.end.coerceIn(s, incoming.text.length)
                        if (s < e) {
                            val bg = when (span.kind) {
                                "delete" -> delBg
                                "keep" -> keepBg
                                "comment" -> commentBg
                                else -> lockBg
                            }
                            addStyle(SpanStyle(background = bg), s, e)
                        }
                    }
                }
                TransformedText(annotated, OffsetMapping.Identity)
            }
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = stringResource(R.string.forge_work_span_hint),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp, max = 180.dp)
                .clip(MaterialTheme.shapes.small)
                .background(colors.surface)
                .border(0.65.dp, colors.outlineVariant, MaterialTheme.shapes.small)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 9.dp, vertical = 7.dp),
        ) {
            BasicTextField(
                value = tfv,
                onValueChange = { incoming ->
                    tfv = tfv.copy(selection = incoming.selection)
                },
                readOnly = true,
                textStyle = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                    color = colors.onSurface,
                ),
                cursorBrush = SolidColor(colors.primary),
                visualTransformation = visualTransformation,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (!tfv.selection.collapsed && text.isNotEmpty()) {
            val s = tfv.selection.min.coerceIn(0, text.length)
            val e = tfv.selection.max.coerceIn(s, text.length)
            if (s < e) {
                val quote = text.substring(s, e)
                actionButtons(s, e, quote) {
                    tfv = tfv.copy(selection = TextRange(e))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeSpanChipList(
    spans: List<ForgeSpan>,
    onRemove: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        spans.forEachIndexed { idx, span ->
            val kindLabel = when (span.kind) {
                "lock" -> stringResource(R.string.forge_work_mark_lock)
                "delete" -> stringResource(R.string.forge_work_mark_delete)
                "keep" -> stringResource(R.string.forge_work_mark_keep)
                else -> stringResource(R.string.forge_work_mark_comment)
            }
            val snippet = span.quote.replace('\n', ' ').take(22).let {
                if (span.quote.length > 22) "$it…" else it
            }
            val text = buildString {
                append(kindLabel)
                append(" · ")
                append(snippet)
                if (span.comment.isNotBlank()) {
                    append(" — ")
                    append(span.comment.take(18))
                }
            }
            Surface(
                shape = MaterialTheme.shapes.extraSmall,
                color = when (span.kind) {
                    "delete" -> colors.errorContainer.copy(alpha = 0.65f)
                    "keep" -> colors.secondaryContainer.copy(alpha = 0.7f)
                    "comment" -> colors.tertiaryContainer.copy(alpha = 0.7f)
                    else -> colors.primaryContainer.copy(alpha = 0.65f)
                },
            ) {
                Row(
                    modifier = Modifier.padding(start = 7.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = stringResource(R.string.forge_work_remove),
                        modifier = Modifier
                            .size(14.dp)
                            .clickable { onRemove(idx) },
                    )
                }
            }
        }
    }
}

/**
 * Collapsible target template picker (built-in + user templates).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeTemplatePickerRow(
    selectedTemplateId: String?,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val repository = koinInject<DistillRepository>()
    val templateLoader = koinInject<DistillTemplateLoader>()
    var templates by remember { mutableStateOf<List<DistillTemplate>>(emptyList()) }

    LaunchedEffect(Unit) {
        templates = try {
            val userTemplates = runCatching { repository.listUserTemplates() }.getOrDefault(emptyList())
            templateLoader.listAllTemplates(userTemplates)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    val currentName = templates.firstOrNull { it.id == selectedTemplateId }?.name
        ?: stringResource(R.string.forge_work_template_default)

    ForgeCollapsibleSection(
        title = stringResource(R.string.forge_work_template_label),
        summary = currentName,
        defaultExpanded = false,
        modifier = modifier,
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            CliChoiceChip(
                label = stringResource(R.string.forge_work_template_default),
                selected = selectedTemplateId.isNullOrBlank(),
                onClick = { onSelect(null) },
            )
            templates.forEach { tpl ->
                CliChoiceChip(
                    label = tpl.name,
                    selected = selectedTemplateId == tpl.id,
                    onClick = { onSelect(tpl.id) },
                )
            }
        }
    }
}

/**
 * Reusable Trial Task Bank & inline task editor + optional Writing Identity / Assistant picker.
 * Queries public tasks via `DistillTrialService.publicTasks()` per contract, and style-scoped
 * tasks via `DistillTrialService.library(styleId)` when a real styleId is present.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeTaskSection(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styleIdForBank: String? = null,
    showIdentityConfig: Boolean = true,
    compactDefault: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val trialService = koinInject<DistillTrialService>()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme

    var bankOpen by remember { mutableStateOf(false) }
    var bankScopeStyle by remember { mutableStateOf(false) }
    var publicTasks by remember { mutableStateOf<List<DistillTrialTask>>(emptyList()) }
    var styleTasks by remember { mutableStateOf<List<DistillTrialTask>>(emptyList()) }
    var editingTask by remember { mutableStateOf<DistillTrialTask?>(null) }

    LaunchedEffect(bankOpen, styleIdForBank) {
        if (!bankOpen) return@LaunchedEffect
        publicTasks = try {
            runCatching { trialService.publicTasks() }.getOrDefault(emptyList()).filterNot { it.deleted }
        } catch (e: CancellationException) {
            throw e
        }
        styleTasks = if (!styleIdForBank.isNullOrBlank()) {
            try {
                runCatching { trialService.library(styleIdForBank).tasks }
                    .getOrDefault(emptyList())
                    .filter { it.styleId == styleIdForBank && !it.deleted }
            } catch (e: CancellationException) {
                throw e
            }
        } else {
            emptyList()
        }
    }

    val contentBlock: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (draft.tasks.isEmpty()) {
                Text(
                    text = stringResource(R.string.forge_work_task_empty_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    draft.tasks.forEachIndexed { idx, task ->
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = colors.surface,
                            border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.65f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 9.dp, vertical = 7.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = task.title.ifBlank { "#${idx + 1}" },
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    CompactInlineTag(
                                        text = forgeTaskModeLabel(task.mode),
                                        containerColor = colors.surfaceContainerHighest,
                                        contentColor = colors.onSurfaceVariant,
                                    )
                                    IconButton(
                                        onClick = { editingTask = task },
                                        modifier = Modifier.size(28.dp),
                                    ) {
                                        Icon(HugeIcons.PencilEdit01, stringResource(R.string.forge_work_edit), Modifier.size(14.dp))
                                    }
                                    IconButton(
                                        onClick = {
                                            onChange(draft.copy(tasks = draft.tasks.filterNot { it.id == task.id }))
                                        },
                                        modifier = Modifier.size(28.dp),
                                    ) {
                                        Icon(
                                            HugeIcons.Delete01,
                                            stringResource(R.string.forge_work_remove),
                                            Modifier.size(14.dp),
                                            tint = colors.error,
                                        )
                                    }
                                }
                                Text(
                                    text = task.prompt,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurface,
                                )
                                if (task.focus.isNotBlank()) {
                                    Text(
                                        text = task.focus,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.primary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = { bankOpen = !bankOpen },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(stringResource(R.string.forge_work_task_bank), style = MaterialTheme.typography.labelMedium)
                }
                OutlinedButton(
                    onClick = {
                        editingTask = DistillTrialTask(
                            id = Uuid.random().toString(),
                            styleId = null,
                            title = "",
                            mode = "free",
                            prompt = "",
                        )
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Icon(HugeIcons.Add01, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.forge_work_task_new), style = MaterialTheme.typography.labelMedium)
                }
            }

            if (bankOpen) {
                Surface(
                    shape = MaterialTheme.shapes.extraSmall,
                    color = colors.surface,
                    border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.65f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (!styleIdForBank.isNullOrBlank()) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                CliChoiceChip(
                                    label = stringResource(R.string.forge_work_task_bank_public),
                                    selected = !bankScopeStyle,
                                    onClick = { bankScopeStyle = false },
                                )
                                CliChoiceChip(
                                    label = stringResource(R.string.forge_work_task_bank_style),
                                    selected = bankScopeStyle,
                                    onClick = { bankScopeStyle = true },
                                )
                            }
                        }
                        val shown = if (bankScopeStyle && !styleIdForBank.isNullOrBlank()) styleTasks else publicTasks
                        val activeIds = remember(draft.tasks) { draft.tasks.map { it.id }.toSet() }
                        shown.forEach { bankTask ->
                            val checked = bankTask.id in activeIds
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.extraSmall)
                                    .clickable {
                                        val next = if (checked) {
                                            draft.tasks.filterNot { it.id == bankTask.id }
                                        } else {
                                            draft.tasks + bankTask
                                        }
                                        onChange(draft.copy(tasks = next))
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = null,
                                )
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = bankTask.title.ifBlank { bankTask.prompt.take(24) },
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = bankTask.prompt,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (showIdentityConfig) {
                ForgeIdentityPicker(draft = draft, onChange = onChange)
            }
        }
    }

    if (compactDefault) {
        ForgeCollapsibleSection(
            title = stringResource(R.string.forge_work_tasks_title),
            summary = stringResource(R.string.forge_work_tasks_count, draft.tasks.size),
            defaultExpanded = draft.tasks.isEmpty(),
            modifier = modifier,
        ) {
            contentBlock()
        }
    } else {
        ForgeSectionCard(modifier = modifier) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.forge_work_tasks_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.forge_work_tasks_count, draft.tasks.size),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
            contentBlock()
        }
    }

    editingTask?.let { initial ->
        ForgeTaskEditorDialog(
            initial = initial,
            styleIdForBank = styleIdForBank,
            onDismiss = { editingTask = null },
            onConfirm = { updated ->
                val exists = draft.tasks.any { it.id == updated.id }
                val next = if (exists) {
                    draft.tasks.map { if (it.id == updated.id) updated else it }
                } else {
                    draft.tasks + updated
                }
                onChange(draft.copy(tasks = next))
                editingTask = null
            },
            onSaveToBank = { taskToSave, targetStyleId ->
                scope.launch {
                    runCatching {
                        val prepared = taskToSave.copy(
                            id = Uuid.random().toString(),
                            styleId = targetStyleId,
                            revision = 0,
                            builtIn = false,
                        )
                        trialService.saveTask(prepared)
                    }.onSuccess { saved ->
                        if (targetStyleId == null) {
                            publicTasks = publicTasks.filterNot { it.id == saved.id } + saved
                        } else {
                            styleTasks = styleTasks.filterNot { it.id == saved.id } + saved
                        }
                        toaster.show(context.getString(R.string.forge_work_task_saved), ToastType.Success)
                    }.onFailure { err ->
                        toaster.show(
                            context.getString(R.string.forge_work_task_save_failed, err.message ?: ""),
                            ToastType.Error,
                        )
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeTaskEditorDialog(
    initial: DistillTrialTask,
    styleIdForBank: String?,
    onDismiss: () -> Unit,
    onConfirm: (DistillTrialTask) -> Unit,
    onSaveToBank: ((DistillTrialTask, targetStyleId: String?) -> Unit)? = null,
) {
    var title by remember(initial.id) { mutableStateOf(initial.title) }
    var mode by remember(initial.id) { mutableStateOf(initial.mode.ifBlank { "free" }) }
    var prompt by remember(initial.id) { mutableStateOf(initial.prompt) }
    var material by remember(initial.id) { mutableStateOf(initial.material) }
    var focus by remember(initial.id) { mutableStateOf(initial.focus) }
    val valid = prompt.isNotBlank() && (mode == "free" || material.isNotBlank())

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.forge_work_task_new)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    placeholder = { Text(stringResource(R.string.forge_work_task_title_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    listOf("free", "rewrite", "continue").forEach { option ->
                        CliChoiceChip(
                            label = forgeTaskModeLabel(option),
                            selected = mode == option,
                            onClick = { mode = option },
                        )
                    }
                }
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    placeholder = { Text(stringResource(R.string.forge_work_task_prompt_hint)) },
                    minLines = 2,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (mode != "free") {
                    OutlinedTextField(
                        value = material,
                        onValueChange = { material = it },
                        placeholder = { Text(stringResource(R.string.forge_work_task_material_hint)) },
                        minLines = 2,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = focus,
                    onValueChange = { focus = it },
                    placeholder = { Text(stringResource(R.string.forge_work_task_focus_hint)) },
                    minLines = 1,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (onSaveToBank != null && valid) {
                    val currentTask = initial.copy(
                        title = title.trim(),
                        mode = mode,
                        prompt = prompt.trim(),
                        material = material,
                        focus = focus.trim(),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        OutlinedButton(
                            onClick = { onSaveToBank(currentTask, null) },
                            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                        ) {
                            Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(13.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.forge_work_task_save_public), style = MaterialTheme.typography.labelSmall)
                        }
                        if (!styleIdForBank.isNullOrBlank()) {
                            OutlinedButton(
                                onClick = { onSaveToBank(currentTask, styleIdForBank) },
                                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                            ) {
                                Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(13.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.forge_work_task_save_style), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm(
                        initial.copy(
                            title = title.trim(),
                            mode = mode,
                            prompt = prompt.trim(),
                            material = if (mode == "free") "" else material,
                            focus = focus.trim(),
                        ),
                    )
                },
                enabled = valid,
            ) {
                Text(stringResource(R.string.forge_work_done))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.forge_work_cancel))
            }
        },
    )
}

@Composable
internal fun forgeTaskModeLabel(mode: String): String = when (mode) {
    "rewrite" -> stringResource(R.string.forge_work_task_mode_rewrite)
    "continue" -> stringResource(R.string.forge_work_task_mode_continue)
    else -> stringResource(R.string.forge_work_task_mode_free)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeIdentityPicker(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
) {
    val settingsStore = koinInject<SettingsStore>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val assistants = remember(settings.assistants, draft.assistantId) {
        settings.assistants.filter { it.enabled || it.id.toString() == draft.assistantId }
    }
    val selectedAssistant = assistants.firstOrNull { it.id.toString() == draft.assistantId }
    val summary = selectedAssistant?.let { it.name.ifBlank { stringResource(assistantNameFallback(it.id)) } }
        ?: stringResource(R.string.forge_work_identity_standalone)

    ForgeCollapsibleSection(
        title = stringResource(R.string.forge_work_identity_section),
        summary = summary,
        defaultExpanded = false,
    ) {
        OutlinedTextField(
            value = draft.identity,
            onValueChange = { onChange(draft.copy(identity = it)) },
            placeholder = { Text(stringResource(R.string.forge_work_identity_hint)) },
            minLines = 2,
            maxLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
        if (draft.identity != DistillMergeDefaults.DEFAULT_PARTNER_IDENTITY) {
            TextButton(
                onClick = { onChange(draft.copy(identity = DistillMergeDefaults.DEFAULT_PARTNER_IDENTITY)) },
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
            ) {
                Text(stringResource(R.string.forge_work_reset), style = MaterialTheme.typography.labelSmall)
            }
        }
        if (assistants.isNotEmpty()) {
            Text(
                text = stringResource(R.string.forge_work_assistant_label),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CliChoiceChip(
                    label = stringResource(R.string.forge_work_assistant_none),
                    selected = draft.assistantId.isNullOrBlank(),
                    onClick = { onChange(draft.copy(assistantId = null)) },
                )
                assistants.forEach { assistant ->
                    val idStr = assistant.id.toString()
                    CliChoiceChip(
                        label = assistant.name.ifBlank { stringResource(assistantNameFallback(assistant.id)) },
                        selected = draft.assistantId == idStr,
                        onClick = { onChange(draft.copy(assistantId = idStr)) },
                    )
                }
            }
        }
    }
}

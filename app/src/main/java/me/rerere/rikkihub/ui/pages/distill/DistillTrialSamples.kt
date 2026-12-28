package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Star
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillReadingSample
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.ui.theme.ReadingSurface
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.ui.theme.composerSurface

private sealed interface SampleEditorTarget {
    data object Create : SampleEditorTarget
    data class Edit(val sample: DistillReadingSample) : SampleEditorTarget
}

@Composable
internal fun DistillTrialSamplesSection(
    styleId: String,
    samples: List<DistillReadingSample>,
    busy: Boolean,
    onCreateSample: (title: String, text: String) -> Unit,
    onUpdateSample: (DistillReadingSample) -> Unit,
    onSetDefault: (DistillReadingSample) -> Unit,
    onMoveSample: (sample: DistillReadingSample, delta: Int) -> Unit,
    onDeleteSample: (DistillReadingSample) -> Unit,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val activeSamples = remember(samples) {
        samples.filterNot { it.deleted }.sortedWith(compareBy<DistillReadingSample> { it.orderIndex }.thenBy { it.id })
    }
    var selectedId by remember(activeSamples) {
        mutableStateOf(
            activeSamples.firstOrNull { it.isDefault }?.id ?: activeSamples.firstOrNull()?.id,
        )
    }
    val currentIdx = activeSamples.indexOfFirst { it.id == selectedId }.let { if (it >= 0) it else 0 }
    val currentSample = activeSamples.getOrNull(currentIdx)

    var editorTarget by remember { mutableStateOf<SampleEditorTarget?>(null) }

    Column(modifier = modifier.fillMaxSize().testTag("distill_trial_samples_section")) {
        if (activeSamples.isEmpty()) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(AppSpacing.lg),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_trial_samples_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.distill_trial_sample_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    Button(
                        onClick = { editorTarget = SampleEditorTarget.Create },
                        enabled = !busy,
                        modifier = Modifier.testTag("distill_trial_sample_add_empty"),
                    ) {
                        Icon(HugeIcons.Add01, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.distill_trial_sample_add))
                    }
                }
            }
        } else {
            if (activeSamples.size > 1) {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        itemsIndexed(activeSamples, key = { _, s -> s.id }) { idx, sample ->
                            val title = sample.title.ifBlank { "#${idx + 1}" }
                            val label = if (sample.isDefault) {
                                "$title · ${stringResource(R.string.distill_trial_sample_default_badge)}"
                            } else title
                            CliChoiceChip(
                                label = label,
                                selected = sample.id == currentSample?.id,
                                onClick = { selectedId = sample.id },
                                modifier = Modifier.testTag("distill_trial_sample_chip_${sample.id}"),
                            )
                        }
                    }
                }
                HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))
            }

            if (currentSample != null) {
                var menuOpen by remember(currentSample.id) { mutableStateOf(false) }

                // Clean sample title row: title + default badge + single overflow menu
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = currentSample.title.ifBlank { "#${currentIdx + 1}" },
                            style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp),
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (currentSample.isDefault) {
                            TrialCompactBadge(
                                text = stringResource(R.string.distill_trial_sample_default_badge),
                                highlighted = true,
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        Box {
                            IconButton(
                                onClick = { menuOpen = true },
                                enabled = !busy,
                                modifier = Modifier.size(32.dp).testTag("distill_trial_sample_more"),
                            ) {
                                Icon(
                                    HugeIcons.MoreVertical,
                                    stringResource(R.string.more_options),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            DropdownMenu(
                                expanded = menuOpen,
                                onDismissRequest = { menuOpen = false },
                            ) {
                                if (!currentSample.isDefault) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.distill_trial_sample_set_default)) },
                                        leadingIcon = { Icon(HugeIcons.Star, null, modifier = Modifier.size(16.dp)) },
                                        onClick = {
                                            menuOpen = false
                                            onSetDefault(currentSample)
                                        },
                                        modifier = Modifier.testTag("distill_trial_sample_set_default"),
                                    )
                                }
                                if (activeSamples.size > 1) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.distill_move_up)) },
                                        leadingIcon = { Icon(HugeIcons.ArrowUp01, null, modifier = Modifier.size(16.dp)) },
                                        enabled = currentIdx > 0,
                                        onClick = {
                                            menuOpen = false
                                            onMoveSample(currentSample, -1)
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.distill_move_down)) },
                                        leadingIcon = { Icon(HugeIcons.ArrowDown01, null, modifier = Modifier.size(16.dp)) },
                                        enabled = currentIdx < activeSamples.lastIndex,
                                        onClick = {
                                            menuOpen = false
                                            onMoveSample(currentSample, 1)
                                        },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.distill_trial_sample_rename)) },
                                    leadingIcon = { Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(16.dp)) },
                                    onClick = {
                                        menuOpen = false
                                        editorTarget = SampleEditorTarget.Edit(currentSample)
                                    },
                                )
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.delete), color = colors.error) },
                                    leadingIcon = {
                                        Icon(HugeIcons.Delete01, null, tint = colors.error, modifier = Modifier.size(16.dp))
                                    },
                                    onClick = {
                                        menuOpen = false
                                        onDeleteSample(currentSample)
                                    },
                                )
                            }
                        }
                    }
                }

                // Reading body keyed per sample ID so switching samples resets scroll independently
                key(currentSample.id) {
                    val bodyScroll = rememberScrollState(initial = 0)
                    ReadingSurface(
                        scene = ReadingScene.READ,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .amoledOutline(MaterialTheme.shapes.medium),
                    ) {
                        SelectionContainer {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(bodyScroll)
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = currentSample.text,
                                    style = MaterialTheme.typography.bodyLarge.copy(
                                        fontFamily = FontFamily.Serif,
                                        fontSize = 16.sp,
                                        lineHeight = 27.sp,
                                    ),
                                    modifier = Modifier.testTag("distill_trial_sample_body"),
                                )
                            }
                        }
                    }
                }

                // Bottom bar: Prev/Next + Copy + New Sample
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .composerSurface()
                        .navigationBarsPadding(),
                ) {
                    HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.55f))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (activeSamples.size > 1) {
                            IconButton(
                                onClick = {
                                    if (currentIdx > 0) selectedId = activeSamples[currentIdx - 1].id
                                },
                                enabled = currentIdx > 0,
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(HugeIcons.ArrowLeft01, stringResource(R.string.distill_reader_prev), modifier = Modifier.size(17.dp))
                            }
                            IconButton(
                                onClick = {
                                    if (currentIdx < activeSamples.lastIndex) selectedId = activeSamples[currentIdx + 1].id
                                },
                                enabled = currentIdx < activeSamples.lastIndex,
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(HugeIcons.ArrowRight01, stringResource(R.string.distill_reader_next), modifier = Modifier.size(17.dp))
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        OutlinedButton(
                            onClick = { onCopyText(currentSample.text) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.height(40.dp),
                        ) {
                            Icon(HugeIcons.Copy01, null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(stringResource(R.string.copy))
                        }
                        Button(
                            onClick = { editorTarget = SampleEditorTarget.Create },
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.height(40.dp).testTag("distill_trial_sample_add"),
                        ) {
                            Icon(HugeIcons.Add01, null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(stringResource(R.string.distill_trial_sample_add))
                        }
                    }
                }
            }
        }
    }

    // Single bottom sheet for creating or editing a reading sample
    when (val target = editorTarget) {
        null -> Unit
        SampleEditorTarget.Create -> {
            SampleEditorSheet(
                draftKey = "sample:new:$styleId",
                initialTitle = "",
                initialText = "",
                busy = busy,
                onConfirm = { title, text ->
                    editorTarget = null
                    onCreateSample(title, text)
                },
                onDismiss = { editorTarget = null },
            )
        }
        is SampleEditorTarget.Edit -> {
            SampleEditorSheet(
                draftKey = "sample:${target.sample.id}",
                initialTitle = target.sample.title,
                initialText = target.sample.text,
                busy = busy,
                onConfirm = { title, text ->
                    editorTarget = null
                    onUpdateSample(target.sample.copy(title = title, text = text))
                },
                onDismiss = { editorTarget = null },
            )
        }
    }
}

@Composable
private fun SampleEditorSheet(
    draftKey: String,
    initialTitle: String,
    initialText: String,
    busy: Boolean,
    onConfirm: (title: String, text: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val titleDraft = rememberSheetTextDraft("$draftKey:title", initialTitle)
    val textDraft = rememberSheetTextDraft("$draftKey:text", initialText)
    var title by titleDraft::value
    var text by textDraft::value

    ModalBottomSheet(
        onDismissRequest = rememberGuardedSheetDismiss(sheetState, locked = busy, onDismiss = onDismiss),
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(
                    if (initialText.isEmpty()) R.string.distill_trial_sample_add
                    else R.string.distill_trial_sample_rename,
                ),
                style = MaterialTheme.typography.compactSheetTitle,
            )
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text(stringResource(R.string.distill_trial_sample_title_label)) },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("distill_trial_sample_title_input"),
            )
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(stringResource(R.string.distill_trial_sample_text_label)) },
                minLines = 4,
                maxLines = 12,
                enabled = !busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .testTag("distill_trial_sample_text_input"),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(
                    onClick = {
                        titleDraft.discard()
                        textDraft.discard()
                        onDismiss()
                    },
                    enabled = !busy,
                ) {
                    Text(stringResource(R.string.distill_cancel))
                }
                Button(
                    onClick = {
                        val trimmed = text.trim()
                        val finalTitle = title.trim().ifBlank { trimmed.lineSequence().firstOrNull()?.take(24).orEmpty() }
                        titleDraft.discard()
                        textDraft.discard()
                        onConfirm(finalTitle, trimmed)
                    },
                    enabled = !busy && text.isNotBlank(),
                    modifier = Modifier.testTag("distill_trial_sample_save_confirm"),
                ) {
                    Text(stringResource(R.string.distill_save))
                }
            }
        }
    }
}

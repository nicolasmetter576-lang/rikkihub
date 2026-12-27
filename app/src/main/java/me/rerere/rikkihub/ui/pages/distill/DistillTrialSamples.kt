package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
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
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Star
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillReadingSample
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.ui.theme.ReadingSurface
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.composerSurface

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

    var showCreateDialog by remember { mutableStateOf(false) }
    var editingSample by remember { mutableStateOf<DistillReadingSample?>(null) }

    Column(modifier = modifier.fillMaxSize().testTag("distill_trial_samples_section")) {
        // Standalone hint & sample selector strip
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
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.distill_trial_sample_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = { showCreateDialog = true },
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
                        contentPadding = PaddingValues(horizontal = AppSpacing.sm),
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
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }

            if (currentSample != null) {
                // Sample header & actions
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = currentSample.title.ifBlank { "#${currentIdx + 1}" },
                                    style = MaterialTheme.typography.titleSmall,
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
                            }
                        }

                        if (!currentSample.isDefault) {
                            TextButton(
                                onClick = { onSetDefault(currentSample) },
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                modifier = Modifier.height(28.dp).testTag("distill_trial_sample_set_default"),
                            ) {
                                Icon(HugeIcons.Star, null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(3.dp))
                                Text(stringResource(R.string.distill_trial_sample_set_default), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        if (activeSamples.size > 1) {
                            IconButton(
                                onClick = { onMoveSample(currentSample, -1) },
                                enabled = !busy && currentIdx > 0,
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(HugeIcons.ArrowUp01, stringResource(R.string.distill_move_up), modifier = Modifier.size(15.dp))
                            }
                            IconButton(
                                onClick = { onMoveSample(currentSample, 1) },
                                enabled = !busy && currentIdx < activeSamples.lastIndex,
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(HugeIcons.ArrowDown01, stringResource(R.string.distill_move_down), modifier = Modifier.size(15.dp))
                            }
                        }
                        IconButton(
                            onClick = { editingSample = currentSample },
                            enabled = !busy,
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(HugeIcons.PencilEdit01, stringResource(R.string.distill_trial_sample_rename), modifier = Modifier.size(15.dp))
                        }
                        IconButton(
                            onClick = { onDeleteSample(currentSample) },
                            enabled = !busy,
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(HugeIcons.Delete01, stringResource(R.string.delete), tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(15.dp))
                        }
                    }
                }

                // Reading body
                ReadingSurface(
                    scene = ReadingScene.READ,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = AppSpacing.sm)
                        .clip(MaterialTheme.shapes.medium)
                        .amoledOutline(MaterialTheme.shapes.medium),
                ) {
                    SelectionContainer {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState(initial = 0))
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = currentSample.text,
                                style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 26.sp),
                                modifier = Modifier.testTag("distill_trial_sample_body"),
                            )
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
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (activeSamples.size > 1) {
                            IconButton(
                                onClick = {
                                    if (currentIdx > 0) selectedId = activeSamples[currentIdx - 1].id
                                },
                                enabled = currentIdx > 0,
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(HugeIcons.ArrowLeft01, stringResource(R.string.distill_reader_prev), modifier = Modifier.size(17.dp))
                            }
                            IconButton(
                                onClick = {
                                    if (currentIdx < activeSamples.lastIndex) selectedId = activeSamples[currentIdx + 1].id
                                },
                                enabled = currentIdx < activeSamples.lastIndex,
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(HugeIcons.ArrowRight01, stringResource(R.string.distill_reader_next), modifier = Modifier.size(17.dp))
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        OutlinedButton(
                            onClick = { onCopyText(currentSample.text) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Icon(HugeIcons.Copy01, null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(stringResource(R.string.copy))
                        }
                        Button(
                            onClick = { showCreateDialog = true },
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_trial_sample_add"),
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

    if (showCreateDialog) {
        SampleEditorDialog(
            initialTitle = "",
            initialText = "",
            busy = busy,
            onConfirm = { title, text ->
                showCreateDialog = false
                onCreateSample(title, text)
            },
            onDismiss = { showCreateDialog = false },
        )
    }

    editingSample?.let { target ->
        SampleEditorDialog(
            initialTitle = target.title,
            initialText = target.text,
            busy = busy,
            onConfirm = { title, text ->
                editingSample = null
                onUpdateSample(target.copy(title = title, text = text))
            },
            onDismiss = { editingSample = null },
        )
    }
}

@Composable
private fun SampleEditorDialog(
    initialTitle: String,
    initialText: String,
    busy: Boolean,
    onConfirm: (title: String, text: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var title by remember(initialTitle) { mutableStateOf(initialTitle) }
    var text by remember(initialText) { mutableStateOf(initialText) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (initialText.isEmpty()) R.string.distill_trial_sample_add
                    else R.string.distill_trial_sample_rename,
                ),
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.distill_trial_sample_title_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("distill_trial_sample_title_input"),
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(stringResource(R.string.distill_trial_sample_text_label)) },
                    minLines = 4,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth().testTag("distill_trial_sample_text_input"),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = text.trim()
                    onConfirm(title.trim().ifBlank { trimmed.lineSequence().firstOrNull()?.take(24).orEmpty() }, trimmed)
                },
                enabled = !busy && text.isNotBlank(),
                modifier = Modifier.testTag("distill_trial_sample_save_confirm"),
            ) {
                Text(stringResource(R.string.distill_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.distill_cancel))
            }
        },
    )
}

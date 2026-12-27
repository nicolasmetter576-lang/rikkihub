package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Stop
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.distill.DistillConfig
import me.rerere.rikkihub.data.distill.DistillGeneration
import me.rerere.rikkihub.data.distill.DistillHabitConfig
import me.rerere.rikkihub.data.distill.DistillHabitDefaults
import me.rerere.rikkihub.data.distill.DistillHabitGenerateRequest
import me.rerere.rikkihub.data.distill.DistillHabitProfile
import me.rerere.rikkihub.data.distill.DistillHabitProfileKey
import me.rerere.rikkihub.data.distill.DistillHabitRunStage
import me.rerere.rikkihub.data.distill.DistillHabitRunState
import me.rerere.rikkihub.data.distill.DistillHabitRunStatus
import me.rerere.rikkihub.data.distill.DistillHabitService
import me.rerere.rikkihub.data.distill.DistillHabitStartResult
import me.rerere.rikkihub.data.distill.DistillModelResolution
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.SwitchSize
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle

private fun formatHabitModelLabel(
    model: DistillModelSelection,
    defaultEffortLabel: String,
): String {
    val effort = model.thinkingEffort?.takeIf { it.isNotBlank() } ?: defaultEffortLabel
    return listOfNotNull(
        model.providerName?.takeIf { it.isNotBlank() },
        model.modelName?.takeIf { it.isNotBlank() } ?: model.modelId?.takeIf { it.isNotBlank() },
        effort,
    ).joinToString(" · ")
}

private fun distillHabitErrorLabelRes(errorCode: String?): Int = when (errorCode) {
    DistillHabitService.ERROR_ALREADY_ACTIVE -> R.string.distill_habit_error_already_active
    else -> distillJobErrorLabelRes(errorCode)
}

/**
 * Compact settings card entry mounted inside `TemplateSettingsPane`.
 * Displays current enabled state, active writing model/effort summary, quick toggle, and opens
 * [DistillHabitSettingsSheet] for generation, reuse, preview, and profile management.
 */
@Composable
internal fun DistillHabitSettingsCard(
    config: DistillConfig,
    settings: Settings,
    habitService: DistillHabitService,
    onOpenSheet: () -> Unit,
    onShowMessage: (text: String, isError: Boolean, undoLabel: String?, onUndo: (() -> Unit)?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val runState by habitService.runState.collectAsStateWithLifecycle()
    val habit = config.habitReference
    val defaultEffortLabel = stringResource(R.string.distill_habit_effort_default)
    val saveFailedToast = stringResource(R.string.distill_save_failed)
    val activeProfile = habit.activeProfile
    val matchedKey = remember(settings, habit.selectedWritingModel) {
        DistillHabitProfileKey.resolve(settings, habit.selectedWritingModel)
    }
    val canEnable = (activeProfile?.hasUsableContent == true) ||
        (matchedKey != null && habit.profiles[matchedKey]?.hasUsableContent == true)

    CardGroup(
        modifier = modifier,
        title = { Text(stringResource(R.string.distill_habit_title)) },
    ) {
        item(
            onClick = onOpenSheet,
            modifier = Modifier.testTag("distill_settings_habit_entry"),
            headlineContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_habit_title),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = if (habit.enabled && activeProfile?.hasUsableContent == true) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                    ) {
                        Text(
                            text = stringResource(
                                if (habit.enabled && activeProfile?.hasUsableContent == true) {
                                    R.string.distill_habit_status_on
                                } else {
                                    R.string.distill_habit_status_off
                                },
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (habit.enabled && activeProfile?.hasUsableContent == true) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
            },
            supportingContent = {
                val summary = when {
                    runState.status == DistillHabitRunStatus.STOPPING ->
                        stringResource(R.string.distill_habit_stage_stopping)
                    runState.status == DistillHabitRunStatus.RUNNING -> when (runState.stage) {
                        DistillHabitRunStage.WRITING -> stringResource(
                            R.string.distill_habit_stage_writing,
                            runState.completedSamples + runState.failedSamples,
                            runState.totalSamples,
                        )
                        DistillHabitRunStage.ANALYZING ->
                            stringResource(R.string.distill_habit_stage_analyzing)
                        DistillHabitRunStage.SUMMARIZING ->
                            stringResource(R.string.distill_habit_stage_summarizing)
                        else -> stringResource(R.string.distill_habit_summary_none)
                    }
                    habit.enabled && activeProfile != null ->
                        stringResource(
                            R.string.distill_habit_summary_active,
                            formatHabitModelLabel(activeProfile.model, defaultEffortLabel),
                        )
                    activeProfile != null ->
                        stringResource(
                            R.string.distill_habit_summary_ready_off,
                            formatHabitModelLabel(activeProfile.model, defaultEffortLabel),
                        )
                    else -> stringResource(R.string.distill_habit_summary_none)
                }
                Text(
                    text = summary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            trailingContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Switch(
                        checked = habit.enabled && activeProfile?.hasUsableContent == true,
                        enabled = canEnable,
                        size = SwitchSize.Small,
                        onCheckedChange = { next ->
                            scope.launch {
                                try {
                                    habitService.updateConfig(enabled = next)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    onShowMessage(saveFailedToast, true, null, null)
                                }
                            }
                        },
                        modifier = Modifier.testTag("distill_settings_habit_quick_switch"),
                    )
                    Icon(
                        HugeIcons.ArrowRight01,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                }
            },
        )
    }
}

/**
 * Full bottom sheet for configuring, generating, reusing, previewing, and toggling
 * Model Habit References per `(provider, model, thinkingEffort)`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DistillHabitSettingsSheet(
    config: DistillConfig,
    settings: Settings,
    habitService: DistillHabitService,
    onCopyText: (String) -> Unit,
    onShowMessage: (text: String, isError: Boolean, undoLabel: String?, onUndo: (() -> Unit)?) -> Unit,
    onOpenProviders: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val runState by habitService.runState.collectAsStateWithLifecycle()

    val habit: DistillHabitConfig = config.habitReference
    val activeProfile = habit.activeProfile
    val defaultEffortLabel = stringResource(R.string.distill_habit_effort_default)
    val savedToast = stringResource(R.string.distill_saved)
    val saveFailedToast = stringResource(R.string.distill_save_failed)
    val reusedToast = stringResource(R.string.distill_habit_reused_toast)
    val deletedToast = stringResource(R.string.distill_habit_deleted_toast)

    var busy by remember { mutableStateOf(false) }
    var expandedProfileKey by remember { mutableStateOf<String?>(habit.activeProfileKey) }
    var showPrompts by remember { mutableStateOf(false) }
    var showFullAttachedPreview by remember { mutableStateOf(false) }
    var pendingDeleteKey by remember { mutableStateOf<String?>(null) }

    val resolution = remember(settings, habit.selectedWritingModel) {
        DistillGeneration.resolveTarget(
            settings = settings,
            requestSelection = habit.selectedWritingModel,
        )
    }
    val resolvedKey = remember(resolution) {
        when (resolution) {
            is DistillModelResolution.Ready ->
                DistillHabitProfileKey.fromSelection(resolution.target.selectionSnapshot)
            is DistillModelResolution.Unavailable ->
                resolution.selectionSnapshot.takeIf { !it.modelId.isNullOrBlank() }
                    ?.let { DistillHabitProfileKey.fromSelection(it) }
        }
    }
    val matchedProfile = resolvedKey?.let { habit.profiles[it] }?.takeIf { it.hasUsableContent }
    val canEnable = (activeProfile?.hasUsableContent == true) || matchedProfile != null
    val isRunning = runState.status.isActive
    val canGenerate = resolution is DistillModelResolution.Ready && !isRunning && !busy
    val sortedProfiles = remember(habit.profiles) {
        habit.profiles.values.sortedByDescending { it.updatedAt }
    }
    val samplesPerPrompt = DistillHabitDefaults.normalizeSamplesPerPrompt(habit.samplesPerPrompt)

    fun launchGenerate(forceRegenerate: Boolean) {
        if (!canGenerate) return
        busy = true
        scope.launch {
            try {
                when (
                    val result = habitService.startGeneration(
                        DistillHabitGenerateRequest(
                            writingModel = habit.selectedWritingModel,
                            samplesPerPrompt = samplesPerPrompt,
                            forceRegenerate = forceRegenerate,
                        ),
                    )
                ) {
                    is DistillHabitStartResult.Reused -> {
                        expandedProfileKey = result.profile.key
                        onShowMessage(reusedToast, false, null, null)
                    }
                    is DistillHabitStartResult.Started -> {
                        expandedProfileKey = result.run.profileKey
                    }
                    is DistillHabitStartResult.Rejected -> {
                        onShowMessage(
                            context.getString(distillHabitErrorLabelRes(result.errorCode)),
                            true,
                            null,
                            null,
                        )
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                onShowMessage(saveFailedToast, true, null, null)
            } finally {
                busy = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.9f)
                    .navigationBarsPadding()
                    .padding(horizontal = AppSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.distill_habit_title),
                        style = MaterialTheme.typography.compactSheetTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.distill_cancel))
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_habit_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    // 1. Optional Enable Toggle
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_habit_enable_label),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                                Text(
                                    text = when {
                                        habit.enabled && activeProfile != null ->
                                            formatHabitModelLabel(activeProfile.model, defaultEffortLabel)
                                        !canEnable ->
                                            stringResource(R.string.distill_habit_enable_hint)
                                        activeProfile != null ->
                                            stringResource(
                                                R.string.distill_habit_summary_ready_off,
                                                formatHabitModelLabel(activeProfile.model, defaultEffortLabel),
                                            )
                                        matchedProfile != null ->
                                            formatHabitModelLabel(matchedProfile.model, defaultEffortLabel)
                                        else -> stringResource(R.string.distill_habit_enable_hint)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = habit.enabled && activeProfile?.hasUsableContent == true,
                                enabled = canEnable,
                                size = SwitchSize.Small,
                                onCheckedChange = { next ->
                                    scope.launch {
                                        try {
                                            habitService.updateConfig(enabled = next)
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (_: Exception) {
                                            onShowMessage(saveFailedToast, true, null, null)
                                        }
                                    }
                                },
                                modifier = Modifier.testTag("distill_habit_enable_switch"),
                            )
                        }
                    }

                    // 2. Writing Model, Thinking Effort, Samples & Generate/Reuse
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_habit_writing_model_section),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )

                            SourceModelPickerContent(
                                settings = settings,
                                selection = habit.selectedWritingModel,
                                configDefault = null,
                                isSettingsDefaultMode = true,
                                onSelectionChange = { nextModel ->
                                    scope.launch {
                                        try {
                                            habitService.updateConfig(
                                                updateSelectedWritingModel = true,
                                                selectedWritingModel = nextModel,
                                            )
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (_: Exception) {
                                            onShowMessage(saveFailedToast, true, null, null)
                                        }
                                    }
                                },
                                onOpenProviders = onOpenProviders,
                            )

                            // Samples per prompt selector
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(
                                    text = stringResource(R.string.distill_habit_samples_label),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    listOf(2, 3).forEach { count ->
                                        val totalRequests = DistillHabitDefaults.PROMPTS.size * count + 1
                                        CliChoiceChip(
                                            label = stringResource(
                                                R.string.distill_habit_samples_option,
                                                count,
                                                totalRequests,
                                            ),
                                            selected = samplesPerPrompt == count,
                                            enabled = !isRunning,
                                            onClick = {
                                                scope.launch {
                                                    try {
                                                        habitService.updateConfig(samplesPerPrompt = count)
                                                    } catch (cancel: CancellationException) {
                                                        throw cancel
                                                    } catch (_: Exception) {
                                                        onShowMessage(saveFailedToast, true, null, null)
                                                    }
                                                }
                                            },
                                        )
                                    }
                                }
                            }

                            if (matchedProfile != null) {
                                Surface(
                                    shape = MaterialTheme.shapes.extraSmall,
                                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = stringResource(R.string.distill_habit_match_exists),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                    )
                                }
                            }

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (matchedProfile != null) {
                                    if (habit.activeProfileKey != matchedProfile.key) {
                                        Button(
                                            onClick = { launchGenerate(forceRegenerate = false) },
                                            enabled = canGenerate,
                                            modifier = Modifier.testTag("distill_habit_reuse_button"),
                                        ) {
                                            Icon(HugeIcons.Tick01, null, modifier = Modifier.size(15.dp))
                                            Text(
                                                text = stringResource(R.string.distill_habit_action_reuse),
                                                modifier = Modifier.padding(start = 5.dp),
                                            )
                                        }
                                    }
                                    OutlinedButton(
                                        onClick = { launchGenerate(forceRegenerate = true) },
                                        enabled = canGenerate,
                                        modifier = Modifier.testTag("distill_habit_regenerate_button"),
                                    ) {
                                        Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(15.dp))
                                        Text(
                                            text = stringResource(R.string.distill_habit_action_regenerate),
                                            modifier = Modifier.padding(start = 5.dp),
                                        )
                                    }
                                } else {
                                    Button(
                                        onClick = { launchGenerate(forceRegenerate = false) },
                                        enabled = canGenerate,
                                        modifier = Modifier.testTag("distill_habit_generate_button"),
                                    ) {
                                        Text(stringResource(R.string.distill_habit_action_generate))
                                    }
                                }

                                if (isRunning) {
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                habitService.stopGeneration()
                                            }
                                        },
                                        enabled = runState.status != DistillHabitRunStatus.STOPPING,
                                        modifier = Modifier.testTag("distill_habit_stop_button"),
                                    ) {
                                        Icon(HugeIcons.Stop, null, modifier = Modifier.size(15.dp))
                                        Text(
                                            text = stringResource(R.string.distill_habit_action_stop),
                                            modifier = Modifier.padding(start = 5.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 3. Active Run Progress / Failure Banner
                    HabitRunStatusBanner(runState = runState)

                    // 4. Saved Profiles List
                    Text(
                        text = stringResource(
                            R.string.distill_habit_saved_profiles_title,
                            sortedProfiles.size,
                        ),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )

                    if (sortedProfiles.isEmpty()) {
                        Text(
                            text = stringResource(R.string.distill_habit_saved_profiles_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        sortedProfiles.forEach { profile ->
                            val isSelected = profile.key == habit.activeProfileKey
                            val isExpanded = expandedProfileKey == profile.key
                            HabitProfileCard(
                                profile = profile,
                                isSelected = isSelected,
                                isExpanded = isExpanded,
                                defaultEffortLabel = defaultEffortLabel,
                                onSelect = {
                                    scope.launch {
                                        try {
                                            habitService.updateConfig(
                                                updateActiveProfileKey = true,
                                                activeProfileKey = profile.key,
                                            )
                                            onShowMessage(savedToast, false, null, null)
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (_: Exception) {
                                            onShowMessage(saveFailedToast, true, null, null)
                                        }
                                    }
                                },
                                onToggleExpand = {
                                    expandedProfileKey = if (isExpanded) null else profile.key
                                },
                                onCopy = { onCopyText(profile.formatReferenceBody()) },
                                onDelete = { pendingDeleteKey = profile.key },
                            )
                        }
                    }

                    // 5. Full Attached Text Preview when enabled
                    val enabledText = config.enabledHabitReference
                    if (enabledText.isNotBlank()) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = stringResource(R.string.distill_habit_full_preview_title),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        TextButton(
                                            onClick = { onCopyText(enabledText) },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        ) {
                                            Icon(HugeIcons.Copy01, null, modifier = Modifier.size(14.dp))
                                            Text(
                                                text = stringResource(R.string.distill_action_copy_text),
                                                style = MaterialTheme.typography.labelSmall,
                                                modifier = Modifier.padding(start = 3.dp),
                                            )
                                        }
                                        TextButton(
                                            onClick = { showFullAttachedPreview = !showFullAttachedPreview },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        ) {
                                            Text(
                                                text = stringResource(
                                                    if (showFullAttachedPreview) R.string.distill_habit_action_hide_preview
                                                    else R.string.distill_habit_action_preview,
                                                ),
                                                style = MaterialTheme.typography.labelSmall,
                                            )
                                        }
                                    }
                                }
                                if (showFullAttachedPreview) {
                                    Text(
                                        text = enabledText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }

                    // 6. Collapsible Fixed Prompts Reference
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.distill_habit_prompts_toggle,
                                        DistillHabitDefaults.PROMPTS.size,
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                TextButton(
                                    onClick = { showPrompts = !showPrompts },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                ) {
                                    Icon(
                                        if (showPrompts) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp),
                                    )
                                }
                            }
                            if (showPrompts) {
                                DistillHabitDefaults.PROMPTS.forEachIndexed { idx, item ->
                                    if (idx > 0) HorizontalDivider()
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = "${idx + 1}. ${item.title} · ${item.genre}",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Medium,
                                        )
                                        Text(
                                            text = item.prompt,
                                            style = MaterialTheme.typography.bodySmall,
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
    }

    pendingDeleteKey?.let { keyToDelete ->
        AlertDialog(
            onDismissRequest = { pendingDeleteKey = null },
            title = { Text(stringResource(R.string.distill_habit_delete_confirm_title)) },
            text = { Text(stringResource(R.string.distill_habit_delete_confirm_desc)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteKey = null
                        scope.launch {
                            try {
                                habitService.deleteProfile(keyToDelete)
                                if (expandedProfileKey == keyToDelete) expandedProfileKey = null
                                onShowMessage(deletedToast, false, null, null)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                onShowMessage(saveFailedToast, true, null, null)
                            }
                        }
                    },
                ) {
                    Text(
                        text = stringResource(R.string.distill_habit_action_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteKey = null }) {
                    Text(stringResource(R.string.distill_cancel))
                }
            },
        )
    }
}

@Composable
private fun HabitRunStatusBanner(runState: DistillHabitRunState) {
    if (runState.status.isActive) {
        val done = runState.completedSamples + runState.failedSamples
        val total = runState.totalSamples.coerceAtLeast(1)
        val stageText = when {
            runState.status == DistillHabitRunStatus.STOPPING ->
                stringResource(R.string.distill_habit_stage_stopping)
            runState.stage == DistillHabitRunStage.WRITING ->
                stringResource(R.string.distill_habit_stage_writing, done, runState.totalSamples)
            runState.stage == DistillHabitRunStage.ANALYZING ->
                stringResource(R.string.distill_habit_stage_analyzing)
            runState.stage == DistillHabitRunStage.SUMMARIZING ->
                stringResource(R.string.distill_habit_stage_summarizing)
            else -> ""
        }
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("distill_habit_run_progress"),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stageText,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                )
                if (runState.stage == DistillHabitRunStage.WRITING && runState.totalSamples > 0) {
                    LinearProgressIndicator(
                        progress = { (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }
    } else if (runState.status == DistillHabitRunStatus.FAILED && !runState.errorCode.isNullOrBlank()) {
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("distill_habit_run_error"),
        ) {
            Text(
                text = stringResource(distillHabitErrorLabelRes(runState.errorCode)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(10.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HabitProfileCard(
    profile: DistillHabitProfile,
    isSelected: Boolean,
    isExpanded: Boolean,
    defaultEffortLabel: String,
    onSelect: () -> Unit,
    onToggleExpand: () -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        border = BorderStroke(
            width = 1.dp,
            color = if (isSelected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.outlineVariant,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = formatHabitModelLabel(profile.model, defaultEffortLabel),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (isSelected) {
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Text(
                            text = stringResource(R.string.distill_habit_action_in_use),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }

            Text(
                text = stringResource(
                    R.string.distill_habit_profile_meta,
                    profile.promptCount,
                    profile.sampleCount,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (!isSelected) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_habit_action_use),
                        selected = false,
                        onClick = onSelect,
                    )
                }
                CliChoiceChip(
                    label = stringResource(
                        if (isExpanded) R.string.distill_habit_action_hide_preview
                        else R.string.distill_habit_action_preview,
                    ),
                    selected = isExpanded,
                    onClick = onToggleExpand,
                )
                TextButton(
                    onClick = onCopy,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                ) {
                    Icon(HugeIcons.Copy01, null, modifier = Modifier.size(14.dp))
                    Text(
                        text = stringResource(R.string.distill_action_copy_text),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(start = 3.dp),
                    )
                }
                TextButton(
                    onClick = onDelete,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                ) {
                    Icon(
                        HugeIcons.Delete01,
                        null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = stringResource(R.string.distill_habit_action_delete),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(start = 3.dp),
                    )
                }
            }

            if (isExpanded) {
                HorizontalDivider()
                Text(
                    text = profile.formatReferenceBody(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

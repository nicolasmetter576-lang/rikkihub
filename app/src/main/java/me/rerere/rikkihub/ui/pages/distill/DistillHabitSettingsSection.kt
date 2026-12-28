package me.rerere.rikkihub.ui.pages.distill

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.unit.sp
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
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.SwitchSize
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.amoledOutline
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
 * Borderless 54dp settings row mounted on the Forge Settings home screen.
 * Shows current enabled status, running stage or saved profile summary, an always-responsive quick
 * switch (shows missing-condition hint when no profile exists), and navigates in-page to
 * [DistillHabitSettingsContent].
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
    val enableHint = stringResource(R.string.distill_habit_enable_hint)
    val activeProfile = habit.activeProfile
    val matchedKey = remember(settings, habit.selectedWritingModel) {
        DistillHabitProfileKey.resolve(settings, habit.selectedWritingModel)
    }
    val canEnable = (activeProfile?.hasUsableContent == true) ||
        (matchedKey != null && habit.profiles[matchedKey]?.hasUsableContent == true)
    val isEnabled = habit.enabled && activeProfile?.hasUsableContent == true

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
        isEnabled && activeProfile != null ->
            stringResource(
                R.string.distill_habit_summary_active,
                formatHabitModelLabel(activeProfile.model, defaultEffortLabel),
            )
        habit.profiles.isNotEmpty() ->
            stringResource(R.string.distill_settings_habit_saved_off, habit.profiles.size)
        else -> stringResource(R.string.distill_habit_summary_none)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .clickable(onClick = onOpenSheet)
            .padding(vertical = 8.dp)
            .testTag("distill_settings_habit_entry"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_habit_title),
                    fontSize = 14.5.sp,
                    lineHeight = 20.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                DistillSettingsTag(
                    text = stringResource(
                        if (isEnabled) R.string.distill_habit_status_on
                        else R.string.distill_habit_status_off,
                    ),
                    highlighted = isEnabled,
                )
            }
            Text(
                text = summary,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (canEnable) {
            Switch(
                checked = isEnabled,
                enabled = true,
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
        } else {
            Box(
                modifier = Modifier
                    .clickable { onShowMessage(enableHint, false, null, null) }
                    .padding(4.dp)
                    .testTag("distill_settings_habit_quick_switch"),
            ) {
                Switch(
                    checked = false,
                    enabled = false,
                    onCheckedChange = null,
                    size = SwitchSize.Small,
                )
            }
        }

        Icon(
            HugeIcons.ArrowRight01,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
    }
}

/**
 * Pure in-page content for configuring, generating, reusing, previewing, and toggling
 * Model Habit References per `(provider, model, thinkingEffort)`.
 * Mounted directly inside [TemplateSettingsContent] (zero nested ModalBottomSheet, zero AlertDialog).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DistillHabitSettingsContent(
    config: DistillConfig,
    settings: Settings,
    habitService: DistillHabitService,
    onCopyText: (String) -> Unit,
    onShowMessage: (text: String, isError: Boolean, undoLabel: String?, onUndo: (() -> Unit)?) -> Unit,
    onOpenProviders: () -> Unit,
    modifier: Modifier = Modifier,
    inlineInSheet: Boolean = false,
    pendingDeleteKey: String? = null,
    onPendingDeleteKeyChange: ((String?) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val runState by habitService.runState.collectAsStateWithLifecycle()

    val habit: DistillHabitConfig = config.habitReference
    val activeProfile = habit.activeProfile
    val defaultEffortLabel = stringResource(R.string.distill_habit_effort_default)
    val savedToast = stringResource(R.string.distill_saved)
    val saveFailedToast = stringResource(R.string.distill_save_failed)
    val reusedToast = stringResource(R.string.distill_habit_reused_toast)
    val deletedToast = stringResource(R.string.distill_habit_deleted_toast)
    val enableHint = stringResource(R.string.distill_habit_enable_hint)
    val needModelHint = stringResource(R.string.distill_settings_habit_need_model)

    var busy by remember { mutableStateOf(false) }
    var expandedProfileKey by remember { mutableStateOf<String?>(habit.activeProfileKey) }
    var showPrompts by remember { mutableStateOf(false) }
    var showFullAttachedPreview by remember { mutableStateOf(false) }
    var localPendingDeleteKey by remember { mutableStateOf<String?>(null) }

    val currentPendingDeleteKey = if (onPendingDeleteKeyChange != null) pendingDeleteKey else localPendingDeleteKey
    fun setPendingDeleteKey(key: String?) {
        if (onPendingDeleteKeyChange != null) {
            onPendingDeleteKeyChange(key)
        } else {
            localPendingDeleteKey = key
        }
    }

    if (onPendingDeleteKeyChange == null) {
        BackHandler(enabled = currentPendingDeleteKey != null) {
            localPendingDeleteKey = null
        }
    }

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
    val isEnabled = habit.enabled && activeProfile?.hasUsableContent == true
    val isRunning = runState.status.isActive
    val canGenerate = resolution is DistillModelResolution.Ready && !isRunning && !busy
    val sortedProfiles = remember(habit.profiles) {
        habit.profiles.values.sortedByDescending { it.updatedAt }
    }
    val samplesPerPrompt = DistillHabitDefaults.normalizeSamplesPerPrompt(habit.samplesPerPrompt)

    fun launchGenerate(forceRegenerate: Boolean) {
        if (isRunning || busy) return
        if (resolution !is DistillModelResolution.Ready) {
            onShowMessage(needModelHint, false, null, null)
            return
        }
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

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Enable toggle row (tappable even when no profile yet)
            val toggleShape = RoundedCornerShape(LocalDesign.current.corner)
            Surface(
                shape = toggleShape,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier
                    .fillMaxWidth()
                    .amoledOutline(toggleShape)
                    .clickable(enabled = !canEnable) {
                        onShowMessage(enableHint, false, null, null)
                    },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 54.dp)
                        .padding(horizontal = 10.dp, vertical = 10.dp),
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
                            fontSize = 14.5.sp,
                            lineHeight = 20.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = when {
                                isEnabled && activeProfile != null ->
                                    formatHabitModelLabel(activeProfile.model, defaultEffortLabel)
                                !canEnable -> enableHint
                                activeProfile != null ->
                                    stringResource(
                                        R.string.distill_habit_summary_ready_off,
                                        formatHabitModelLabel(activeProfile.model, defaultEffortLabel),
                                    )
                                matchedProfile != null ->
                                    formatHabitModelLabel(matchedProfile.model, defaultEffortLabel)
                                else -> enableHint
                            },
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = isEnabled,
                        enabled = canEnable,
                        size = SwitchSize.Small,
                        onCheckedChange = if (canEnable) {
                            { next ->
                                scope.launch {
                                    try {
                                        habitService.updateConfig(enabled = next)
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        onShowMessage(saveFailedToast, true, null, null)
                                    }
                                }
                            }
                        } else {
                            null
                        },
                        modifier = Modifier.testTag("distill_habit_enable_switch"),
                    )
                }
            }

            // 2. Writing model, effort, sample count & generate
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_habit_writing_model_section),
                    fontSize = 14.5.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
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
                    inlineInSheet = inlineInSheet,
                )

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.distill_habit_samples_label),
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(2, 3).forEach { count ->
                            val totalRequests = DistillHabitDefaults.PROMPTS.size * count + 1
                            DistillSettingsChip(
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
                    Text(
                        text = stringResource(R.string.distill_habit_match_exists),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (matchedProfile != null) {
                        if (habit.activeProfileKey != matchedProfile.key) {
                            DistillSettingsPrimaryButton(
                                text = stringResource(R.string.distill_habit_action_reuse),
                                leadingIcon = HugeIcons.Tick01,
                                ready = canGenerate,
                                busy = isRunning || busy,
                                onClick = { launchGenerate(forceRegenerate = false) },
                                modifier = Modifier.testTag("distill_habit_reuse_button"),
                            )
                        }
                        OutlinedButton(
                            onClick = { launchGenerate(forceRegenerate = true) },
                            enabled = !isRunning && !busy,
                            modifier = Modifier
                                .heightIn(min = 36.dp)
                                .testTag("distill_habit_regenerate_button"),
                        ) {
                            Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(15.dp))
                            Text(
                                text = stringResource(R.string.distill_habit_action_regenerate),
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                modifier = Modifier.padding(start = 5.dp),
                            )
                        }
                    } else {
                        DistillSettingsPrimaryButton(
                            text = stringResource(R.string.distill_habit_action_generate),
                            ready = canGenerate,
                            busy = isRunning || busy,
                            onClick = { launchGenerate(forceRegenerate = false) },
                            modifier = Modifier.testTag("distill_habit_generate_button"),
                        )
                    }

                    if (isRunning) {
                        OutlinedButton(
                            onClick = {
                                scope.launch { habitService.stopGeneration() }
                            },
                            enabled = runState.status != DistillHabitRunStatus.STOPPING,
                            modifier = Modifier
                                .heightIn(min = 36.dp)
                                .testTag("distill_habit_stop_button"),
                        ) {
                            Icon(HugeIcons.Stop, null, modifier = Modifier.size(15.dp))
                            Text(
                                text = stringResource(R.string.distill_habit_action_stop),
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                modifier = Modifier.padding(start = 5.dp),
                            )
                        }
                    }
                }
            }

            // 3. Active Run Progress / Failure Banner
            HabitRunStatusBanner(runState = runState)

            DistillSettingsDivider()

            // 4. Saved Profiles List
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(
                        R.string.distill_habit_saved_profiles_title,
                        sortedProfiles.size,
                    ),
                    fontSize = 14.5.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                if (sortedProfiles.isEmpty()) {
                    Text(
                        text = stringResource(R.string.distill_habit_saved_profiles_empty),
                        fontSize = 13.sp,
                        lineHeight = 20.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    sortedProfiles.forEachIndexed { idx, profile ->
                        if (idx > 0) DistillSettingsDivider()
                        val isSelected = profile.key == habit.activeProfileKey
                        val isExpanded = expandedProfileKey == profile.key
                        val isConfirmingDelete = currentPendingDeleteKey == profile.key
                        HabitProfileRow(
                            profile = profile,
                            isSelected = isSelected,
                            isExpanded = isExpanded,
                            isConfirmingDelete = isConfirmingDelete,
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
                            onRequestDelete = {
                                setPendingDeleteKey(if (isConfirmingDelete) null else profile.key)
                            },
                            onCancelDelete = { setPendingDeleteKey(null) },
                            onConfirmDelete = {
                                setPendingDeleteKey(null)
                                scope.launch {
                                    try {
                                        habitService.deleteProfile(profile.key)
                                        if (expandedProfileKey == profile.key) expandedProfileKey = null
                                        onShowMessage(deletedToast, false, null, null)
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

            // 5. Full Attached Text Preview when enabled
            val enabledText = config.enabledHabitReference
            if (enabledText.isNotBlank()) {
                DistillSettingsDivider()
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 42.dp)
                            .clickable { showFullAttachedPreview = !showFullAttachedPreview },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.distill_habit_full_preview_title),
                            fontSize = 14.5.sp,
                            lineHeight = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            TextButton(
                                onClick = { onCopyText(enabledText) },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            ) {
                                Icon(HugeIcons.Copy01, null, modifier = Modifier.size(14.dp))
                                Text(
                                    text = stringResource(R.string.distill_action_copy_text),
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                    modifier = Modifier.padding(start = 3.dp),
                                )
                            }
                            Icon(
                                if (showFullAttachedPreview) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    if (showFullAttachedPreview) {
                        SelectionContainer {
                            Text(
                                text = enabledText,
                                fontSize = 14.5.sp,
                                lineHeight = 23.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }

            // 6. Collapsible Fixed Prompts Reference
            DistillSettingsDivider()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 42.dp)
                        .clickable { showPrompts = !showPrompts },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(
                            R.string.distill_habit_prompts_toggle,
                            DistillHabitDefaults.PROMPTS.size,
                        ),
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Icon(
                        if (showPrompts) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
                if (showPrompts) {
                    Text(
                        text = stringResource(R.string.distill_habit_desc),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    DistillHabitDefaults.PROMPTS.forEachIndexed { idx, item ->
                        if (idx > 0) DistillSettingsDivider()
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "${idx + 1}. ${item.title} · ${item.genre}",
                                fontSize = 14.sp,
                                lineHeight = 19.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            SelectionContainer {
                                Text(
                                    text = item.prompt,
                                    fontSize = 13.5.sp,
                                    lineHeight = 21.sp,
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

/**
 * Standalone bottom-sheet host kept for compatibility; Forge Settings mounts
 * [DistillHabitSettingsContent] directly as an in-page sub-view so model pickers never nest sheets.
 */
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
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.9f)
                .navigationBarsPadding()
                .padding(horizontal = AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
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
                    Text(stringResource(R.string.distill_close))
                }
            }

            DistillHabitSettingsContent(
                config = config,
                settings = settings,
                habitService = habitService,
                onCopyText = onCopyText,
                onShowMessage = onShowMessage,
                onOpenProviders = onOpenProviders,
                inlineInSheet = true,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun HabitRunStatusBanner(runState: DistillHabitRunState) {
    val shape = RoundedCornerShape(LocalDesign.current.corner)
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
            shape = shape,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier
                .fillMaxWidth()
                .amoledOutline(shape)
                .testTag("distill_habit_run_progress"),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stageText,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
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
            shape = shape,
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
            modifier = Modifier
                .fillMaxWidth()
                .amoledOutline(shape)
                .testTag("distill_habit_run_error"),
        ) {
            Text(
                text = stringResource(distillHabitErrorLabelRes(runState.errorCode)),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(10.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HabitProfileRow(
    profile: DistillHabitProfile,
    isSelected: Boolean,
    isExpanded: Boolean,
    isConfirmingDelete: Boolean,
    defaultEffortLabel: String,
    onSelect: () -> Unit,
    onToggleExpand: () -> Unit,
    onCopy: () -> Unit,
    onRequestDelete: () -> Unit,
    onCancelDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = formatHabitModelLabel(profile.model, defaultEffortLabel),
                fontSize = 15.sp,
                lineHeight = 21.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (isSelected) {
                DistillSettingsTag(
                    text = stringResource(R.string.distill_habit_action_in_use),
                    highlighted = true,
                )
            }
        }

        Text(
            text = stringResource(
                R.string.distill_habit_profile_meta,
                profile.promptCount,
                profile.sampleCount,
            ),
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (!isSelected) {
                DistillSettingsChip(
                    label = stringResource(R.string.distill_habit_action_use),
                    selected = false,
                    onClick = onSelect,
                )
            }
            DistillSettingsChip(
                label = stringResource(
                    if (isExpanded) R.string.distill_habit_action_hide_preview
                    else R.string.distill_habit_action_preview,
                ),
                selected = isExpanded,
                onClick = onToggleExpand,
            )
            TextButton(
                onClick = onCopy,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Icon(HugeIcons.Copy01, null, modifier = Modifier.size(14.dp))
                Text(
                    text = stringResource(R.string.distill_action_copy_text),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier.padding(start = 3.dp),
                )
            }
            TextButton(
                onClick = onRequestDelete,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Icon(
                    HugeIcons.Delete01,
                    null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = stringResource(R.string.distill_habit_action_delete),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 3.dp),
                )
            }
        }

        if (isConfirmingDelete) {
            val shape = RoundedCornerShape(LocalDesign.current.corner)
            Surface(
                shape = shape,
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                modifier = Modifier
                    .fillMaxWidth()
                    .amoledOutline(shape)
                    .testTag("distill_habit_delete_confirm_inline"),
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_habit_delete_confirm_title),
                        fontSize = 14.sp,
                        lineHeight = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Text(
                        text = stringResource(R.string.distill_habit_delete_confirm_desc),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = onCancelDelete) {
                            Text(stringResource(R.string.distill_cancel))
                        }
                        TextButton(onClick = onConfirmDelete) {
                            Text(
                                text = stringResource(R.string.distill_settings_confirm_delete),
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }

        if (isExpanded) {
            SelectionContainer {
                Text(
                    text = profile.formatReferenceBody(),
                    fontSize = 14.5.sp,
                    lineHeight = 23.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

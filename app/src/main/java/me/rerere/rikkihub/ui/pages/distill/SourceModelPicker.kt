package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.filterByKeywords
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillGeneration
import me.rerere.rikkihub.data.distill.DistillModelResolution
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillTransportMode
import me.rerere.rikkihub.ui.components.ai.CliEfforts
import me.rerere.rikkihub.ui.components.ai.CliParameters
import me.rerere.rikkihub.ui.components.ai.ModelSelector
import me.rerere.rikkihub.ui.components.ai.ReasoningButton
import me.rerere.rikkihub.ui.components.ai.cliFor
import me.rerere.rikkihub.ui.components.ai.selectableFor
import me.rerere.rikkihub.ui.components.ai.selectionLabel
import me.rerere.rikkihub.ui.components.ui.AutoAIIcon
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import kotlin.uuid.Uuid

internal fun DistillModelSelection?.toReasoningLevel(fallback: ReasoningLevel = ReasoningLevel.OFF): ReasoningLevel {
    val raw = this?.thinkingEffort?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return fallback
    return ReasoningLevel.entries.firstOrNull { level ->
        level.name.equals(raw, ignoreCase = true) || level.effort.equals(raw, ignoreCase = true)
    } ?: fallback
}

internal fun DistillModelSelection.normalizeOrNull(): DistillModelSelection? {
    val hasAny = !providerId.isNullOrBlank() ||
        !modelId.isNullOrBlank() ||
        !thinkingEffort.isNullOrBlank() ||
        streamOverride != null
    return if (hasAny) this else null
}

internal fun buildSelectionFromPickedModel(
    model: Model,
    effort: String?,
    providers: List<ProviderSetting>,
    previousStreamOverride: Boolean?,
): DistillModelSelection? {
    if (model.modelId.isBlank()) {
        return DistillModelSelection(streamOverride = previousStreamOverride).normalizeOrNull()
    }
    val parent = providers.firstOrNull { provider -> provider.models.any { it.id == model.id } }
    val effective = model.findProvider(providers, checkOverwrite = true) ?: parent
    return DistillModelSelection(
        providerId = parent?.id?.toString(),
        providerType = effective?.let { DistillGeneration.providerTypeTag(it) },
        providerName = effective?.name?.ifBlank { parent?.name.orEmpty() },
        modelId = model.id.toString(),
        modelName = model.displayName.ifBlank { model.modelId },
        thinkingEffort = effort?.takeIf { it.isNotBlank() },
        streamOverride = if (effective is ProviderSetting.AntigravityCli) null else previousStreamOverride,
    )
}

/**
 * Shared model, provider, thinking-effort, and streaming selector for both the Source tab
 * (per-run/per-style temporary override) and `Screen.SettingDistill` (global default model).
 *
 * Delegates resolution strictly to [DistillGeneration.resolveTarget] so invalid models and
 * SIWC (`phone_chat_only`) are surfaced honestly in-place without silent fallback or auto-switching.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceModelPickerContent(
    settings: Settings,
    selection: DistillModelSelection?,
    configDefault: DistillModelSelection?,
    isSettingsDefaultMode: Boolean,
    onSelectionChange: (DistillModelSelection?) -> Unit,
    onOpenProviders: () -> Unit,
    modifier: Modifier = Modifier,
    inlineInSheet: Boolean = false,
    startModelListExpanded: Boolean = false,
) {
    val resolution = remember(settings, selection, configDefault, isSettingsDefaultMode) {
        if (isSettingsDefaultMode) {
            DistillGeneration.resolveTarget(
                settings = settings,
                configDefaultSelection = selection,
            )
        } else {
            DistillGeneration.resolveTarget(
                settings = settings,
                styleSelection = selection,
                configDefaultSelection = configDefault,
            )
        }
    }

    val readyTarget = (resolution as? DistillModelResolution.Ready)?.target
    val unavailable = resolution as? DistillModelResolution.Unavailable
    val explicitUuid = remember(selection?.modelId) {
        selection?.modelId?.let { Uuid.parseOrNull(it) }
    }
    val activeModelUuid = readyTarget?.model?.id ?: explicitUuid
    val activeCli = settings.providers.cliFor(activeModelUuid)
    val effectiveCliEffort = when {
        readyTarget != null && readyTarget.effectiveProvider is ProviderSetting.AntigravityCli ->
            readyTarget.params.cliEffort
        else -> selection?.thinkingEffort
    }
    val effectiveReasoningLevel = when {
        readyTarget != null && readyTarget.effectiveProvider !is ProviderSetting.AntigravityCli ->
            readyTarget.params.reasoningLevel
        else -> selection.toReasoningLevel()
    }
    val effectiveStreamOverride = selection?.streamOverride
        ?: if (!isSettingsDefaultMode) configDefault?.streamOverride else null
    val assistantStreamDefault = settings.getCurrentAssistant().streamOutput
    var inlineListExpanded by remember(inlineInSheet, startModelListExpanded) {
        mutableStateOf(inlineInSheet && startModelListExpanded)
    }

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (inlineInSheet) {
                InlineSheetModelPicker(
                    settings = settings,
                    currentModelId = if (selection?.modelId != null) activeModelUuid else readyTarget?.model?.id,
                    currentCliEffort = effectiveCliEffort,
                    allowClear = selection?.modelId != null,
                    expanded = inlineListExpanded,
                    onToggleExpanded = { inlineListExpanded = !inlineListExpanded },
                    onClear = {
                        onSelectionChange(
                            DistillModelSelection(streamOverride = selection?.streamOverride).normalizeOrNull(),
                        )
                    },
                    onSelectWithEffort = { model, effort ->
                        onSelectionChange(
                            buildSelectionFromPickedModel(
                                model = model,
                                effort = effort,
                                providers = settings.providers,
                                previousStreamOverride = selection?.streamOverride,
                            ),
                        )
                        inlineListExpanded = false
                    },
                    onOpenProviders = onOpenProviders,
                    testTag = if (isSettingsDefaultMode) "distill_settings_model_selector"
                    else "distill_source_model_selector",
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    ModelSelector(
                        modelId = if (selection?.modelId != null) activeModelUuid else readyTarget?.model?.id,
                        providers = settings.providers,
                        type = ModelType.CHAT,
                        allowClear = selection?.modelId != null,
                        currentCliEffort = effectiveCliEffort,
                        onClear = {
                            onSelectionChange(
                                DistillModelSelection(streamOverride = selection?.streamOverride).normalizeOrNull(),
                            )
                        },
                        onSelectWithEffort = { model, effort ->
                            onSelectionChange(
                                buildSelectionFromPickedModel(
                                    model = model,
                                    effort = effort,
                                    providers = settings.providers,
                                    previousStreamOverride = selection?.streamOverride,
                                ),
                            )
                        },
                        modifier = Modifier.testTag(
                            if (isSettingsDefaultMode) "distill_settings_model_selector"
                            else "distill_source_model_selector",
                        ),
                    )
                }
            }

            // Honest resolved provider / model / thinking effort summary
            if (readyTarget != null) {
                val providerLabel = readyTarget.selectionSnapshot.providerName.orEmpty()
                val modelLabel = readyTarget.selectionSnapshot.modelName.orEmpty()
                val effortLabel = readyTarget.selectionSnapshot.thinkingEffort
                val transportLabel = when (readyTarget.transport) {
                    DistillTransportMode.AGY_STREAM -> stringResource(R.string.agy_provider)
                    DistillTransportMode.API_STREAM -> stringResource(R.string.distill_source_stream_on)
                    DistillTransportMode.API_NON_STREAM -> stringResource(R.string.distill_source_stream_off)
                }
                val summary = listOfNotNull(
                    providerLabel.takeIf { it.isNotBlank() },
                    modelLabel.takeIf { it.isNotBlank() },
                    effortLabel?.takeIf { it.isNotBlank() },
                    transportLabel,
                ).joinToString(" · ")

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("distill_model_resolved_summary"),
                    )
                    val scopeHint = when {
                        readyTarget.usedFallbackChatModel ->
                            stringResource(R.string.distill_source_model_follow_chat)
                        !isSettingsDefaultMode && selection?.modelId != null ->
                            stringResource(R.string.distill_source_model_temp_override_hint)
                        !isSettingsDefaultMode && configDefault?.modelId != null ->
                            stringResource(R.string.distill_source_model_using_default)
                        else -> null
                    }
                    if (scopeHint != null) {
                        Text(
                            text = scopeHint,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Unavailable / SIWC / Missing model inline explanation (never silently re-routes)
            if (unavailable != null) {
                val isSiwc = unavailable.errorCode == DistillErrorCodes.SIWC_PHONE_CHAT_ONLY
                val isNoModel = unavailable.errorCode == DistillErrorCodes.NO_MODEL
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = if (isNoModel) {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    } else {
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("distill_model_issue_${unavailable.errorCode}"),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val savedName = unavailable.selectionSnapshot.modelName?.takeIf { it.isNotBlank() }
                        val message = when (unavailable.errorCode) {
                            DistillErrorCodes.SIWC_PHONE_CHAT_ONLY ->
                                stringResource(R.string.distill_job_error_siwc)
                            DistillErrorCodes.MODEL_UNAVAILABLE ->
                                if (savedName != null) {
                                    stringResource(R.string.distill_source_model_missing_named, savedName)
                                } else {
                                    stringResource(R.string.distill_job_error_model_unavailable)
                                }
                            else -> stringResource(distillJobErrorLabelRes(unavailable.errorCode))
                        }
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isNoModel) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                        )
                        if (isSiwc) {
                            Text(
                                text = stringResource(R.string.distill_source_siwc_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (isNoModel || unavailable.errorCode == DistillErrorCodes.PROVIDER_DISABLED) {
                            TextButton(
                                onClick = onOpenProviders,
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.model_list_setup_provider),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }

            // Thinking effort / CLI effort controls
            if (readyTarget != null) {
                if (activeCli != null && activeModelUuid != null) {
                    CliParameters(
                        provider = activeCli,
                        modelId = activeModelUuid,
                        effort = effectiveCliEffort,
                    ) { newEffort ->
                        val base = selection?.takeIf { !it.modelId.isNullOrBlank() }
                            ?: readyTarget.selectionSnapshot
                        onSelectionChange(
                            base.copy(thinkingEffort = newEffort).normalizeOrNull(),
                        )
                    }
                } else {
                    if (inlineInSheet) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.agy_effort),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.testTag("distill_model_reasoning_inline"),
                            ) {
                                ReasoningLevel.entries.forEach { level ->
                                    CliChoiceChip(
                                        label = stringResource(reasoningLevelLabelRes(level)),
                                        selected = effectiveReasoningLevel == level,
                                        onClick = {
                                            val base = selection?.takeIf { !it.modelId.isNullOrBlank() }
                                                ?: readyTarget.selectionSnapshot
                                            onSelectionChange(
                                                base.copy(thinkingEffort = level.effort).normalizeOrNull(),
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.agy_effort),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            ReasoningButton(
                                reasoningLevel = effectiveReasoningLevel,
                                onUpdateReasoningLevel = { level ->
                                    val base = selection?.takeIf { !it.modelId.isNullOrBlank() }
                                        ?: readyTarget.selectionSnapshot
                                    onSelectionChange(
                                        base.copy(thinkingEffort = level.effort).normalizeOrNull(),
                                    )
                                },
                                modifier = Modifier.testTag("distill_model_reasoning_button"),
                            )
                        }
                    }

                    // Per-run / default streaming override for non-AGY providers
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.assistant_page_stream_output),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val followSuffix = stringResource(
                            if (assistantStreamDefault) R.string.distill_source_stream_on
                            else R.string.distill_source_stream_off,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CliChoiceChip(
                                label = stringResource(R.string.distill_source_stream_follow, followSuffix),
                                selected = effectiveStreamOverride == null,
                                onClick = {
                                    val base = selection ?: DistillModelSelection()
                                    onSelectionChange(base.copy(streamOverride = null).normalizeOrNull())
                                },
                                modifier = Modifier.testTag("distill_stream_follow"),
                            )
                            CliChoiceChip(
                                label = stringResource(R.string.distill_source_stream_on),
                                selected = effectiveStreamOverride == true,
                                onClick = {
                                    val base = selection ?: DistillModelSelection()
                                    onSelectionChange(base.copy(streamOverride = true))
                                },
                                modifier = Modifier.testTag("distill_stream_on"),
                            )
                            CliChoiceChip(
                                label = stringResource(R.string.distill_source_stream_off),
                                selected = effectiveStreamOverride == false,
                                onClick = {
                                    val base = selection ?: DistillModelSelection()
                                    onSelectionChange(base.copy(streamOverride = false))
                                },
                                modifier = Modifier.testTag("distill_stream_off"),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun reasoningLevelLabelRes(level: ReasoningLevel): Int = when (level) {
    ReasoningLevel.OFF -> R.string.reasoning_off
    ReasoningLevel.AUTO -> R.string.reasoning_auto
    ReasoningLevel.LOW -> R.string.reasoning_light
    ReasoningLevel.MEDIUM -> R.string.reasoning_medium
    ReasoningLevel.HIGH -> R.string.reasoning_heavy
    ReasoningLevel.XHIGH -> R.string.reasoning_xhigh
    ReasoningLevel.MAX -> R.string.reasoning_max
}

@Composable
private fun InlineSheetModelPicker(
    settings: Settings,
    currentModelId: Uuid?,
    currentCliEffort: String?,
    allowClear: Boolean,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onClear: () -> Unit,
    onSelectWithEffort: (Model, String?) -> Unit,
    onOpenProviders: () -> Unit,
    testTag: String,
) {
    val currentModel = remember(settings.providers, currentModelId) {
        currentModelId?.let { settings.providers.findModelById(it) }
    }
    var searchQuery by remember { mutableStateOf("") }
    val selectableProviders = remember(settings.providers) {
        settings.providers.selectableFor(ModelType.CHAT)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(
            onClick = onToggleExpanded,
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(testTag),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 42.dp)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                currentModel?.let {
                    AutoAIIcon(
                        model = it,
                        providerAvatar = it.findProvider(settings.providers, checkOverwrite = false)?.avatar,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Text(
                    text = currentModel?.selectionLabel(settings.providers, currentCliEffort)
                        ?: stringResource(R.string.model_list_select_model),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (allowClear) {
                    IconButton(
                        onClick = onClear,
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.distill_mat_model_clear_override),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        if (expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("distill_inline_model_list"),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text(stringResource(R.string.distill_mat_model_search_hint)) },
                    leadingIcon = { Icon(HugeIcons.Search01, null, modifier = Modifier.size(16.dp)) },
                    trailingIcon = if (searchQuery.isNotEmpty()) {
                        {
                            IconButton(
                                onClick = { searchQuery = "" },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Cancel01,
                                    contentDescription = stringResource(R.string.setting_page_search_clear),
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    } else null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                val filteredGroups = remember(selectableProviders, searchQuery) {
                    val trimmed = searchQuery.trim()
                    selectableProviders.mapNotNull { provider ->
                        val providerHit = trimmed.isNotEmpty() &&
                            provider.name.contains(trimmed, ignoreCase = true)
                        val chatModels = provider.models.filter { it.type == ModelType.CHAT }
                        val matched = if (trimmed.isEmpty() || providerHit) {
                            chatModels
                        } else {
                            chatModels.filterByKeywords(trimmed)
                        }
                        if (matched.isEmpty()) null else provider to matched
                    }
                }

                val hasAnyChatModel = remember(selectableProviders) {
                    selectableProviders.any { p -> p.models.any { it.type == ModelType.CHAT } }
                }

                if (!hasAnyChatModel) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.distill_source_no_model_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onOpenProviders) {
                            Text(stringResource(R.string.model_list_setup_provider))
                        }
                    }
                } else if (filteredGroups.isEmpty()) {
                    Text(
                        text = stringResource(R.string.distill_mat_model_no_match),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                } else {
                    // Providers can list hundreds of models, so only the visible rows are composed.
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        filteredGroups.forEachIndexed { groupIdx, (provider, models) ->
                            item {
                                if (groupIdx > 0) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                        modifier = Modifier.padding(vertical = 4.dp),
                                    )
                                }
                                Text(
                                    text = provider.name,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                )
                            }
                            items(models) { model ->
                                InlineModelRow(
                                    provider = provider,
                                    model = model,
                                    isSelected = model.id == currentModelId,
                                    currentCliEffort = currentCliEffort,
                                    onSelectWithEffort = onSelectWithEffort,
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
private fun InlineModelRow(
    provider: ProviderSetting,
    model: Model,
    isSelected: Boolean,
    currentCliEffort: String?,
    onSelectWithEffort: (Model, String?) -> Unit,
) {
    val cliProvider = provider as? ProviderSetting.AntigravityCli
    val cliInfo = cliProvider?.catalog?.get(model.modelId)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable {
                onSelectWithEffort(
                    model,
                    if (cliProvider != null && isSelected) currentCliEffort else null,
                )
            }
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AutoAIIcon(
                model = model,
                providerAvatar = provider.avatar,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = model.displayName.ifBlank { model.modelId },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (isSelected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (isSelected) {
                Icon(
                    imageVector = HugeIcons.Tick01,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        if (cliProvider != null && cliInfo != null && cliInfo.efforts.isNotEmpty() && isSelected) {
            CliEfforts(
                info = cliInfo,
                current = currentCliEffort,
                selected = true,
                onSelect = { effort -> onSelectWithEffort(model, effort) },
            )
        }
    }
}

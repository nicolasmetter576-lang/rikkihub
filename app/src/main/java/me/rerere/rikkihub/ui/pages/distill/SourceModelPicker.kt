package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillGeneration
import me.rerere.rikkihub.data.distill.DistillModelResolution
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillTransportMode
import me.rerere.rikkihub.ui.components.ai.CliParameters
import me.rerere.rikkihub.ui.components.ai.ModelSelector
import me.rerere.rikkihub.ui.components.ai.ReasoningButton
import me.rerere.rikkihub.ui.components.ai.cliFor
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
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

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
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

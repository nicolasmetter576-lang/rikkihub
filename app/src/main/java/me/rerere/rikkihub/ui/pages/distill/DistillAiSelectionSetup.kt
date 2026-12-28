package me.rerere.rikkihub.ui.pages.distill

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.InformationCircle
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillJobUsage
import me.rerere.rikkihub.data.distill.DistillMaterial
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillSampling
import me.rerere.rikkihub.data.distill.DistillSelectionCandidateOrigin
import me.rerere.rikkihub.data.distill.DistillSelectionErrorCodes
import me.rerere.rikkihub.data.distill.DistillSelectionPhase
import me.rerere.rikkihub.data.distill.DistillSelectionPreview
import me.rerere.rikkihub.data.distill.DistillSelectionReviewMode
import me.rerere.rikkihub.data.distill.DistillSelectionService
import me.rerere.rikkihub.data.distill.DistillSelectionStaleReason
import me.rerere.rikkihub.data.distill.DistillSelectionState
import me.rerere.rikkihub.data.distill.DistillSelectionStatus
import me.rerere.rikkihub.data.distill.DistillSelectionUnconfirmedKind
import me.rerere.rikkihub.data.distill.DistillTemplateBlock
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.SwitchSize
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import java.text.NumberFormat

internal data class SelectionFocusSummary(
    val rangeCount: Int,
    val totalChars: Int,
)

internal fun computeManualFocusSummary(
    materials: List<DistillMaterial>,
    materialMode: String,
    targetBlocks: List<DistillTemplateBlock>,
): SelectionFocusSummary {
    val targetIds = targetBlocks.mapTo(HashSet()) { it.id }
    var count = 0
    var chars = 0
    for (mat in materials) {
        if (materialMode == DistillSelectionService.MODE_ASSIGNED &&
            !isAssignedToTargets(mat.blockIds, targetIds)
        ) {
            continue
        }
        if (mat.sampling.mode == DistillSampling.MODE_MANUAL && mat.sampling.ranges.isNotEmpty()) {
            count += mat.sampling.ranges.size
            chars += mat.sampling.ranges.sumOf { (it.end - it.start).coerceAtLeast(0) }
        }
    }
    return SelectionFocusSummary(rangeCount = count, totalChars = chars)
}

internal fun isAssignedToTargets(
    materialBlockIds: List<String>,
    targetBlockIds: Set<String>,
): Boolean {
    if (materialBlockIds.isEmpty()) return false
    if (targetBlockIds.isEmpty()) return true
    return materialBlockIds.any { it in targetBlockIds }
}

@Composable
internal fun selectionBlockDisplayName(
    blockId: String,
    targetBlocks: List<DistillTemplateBlock>,
): String {
    val block = targetBlocks.firstOrNull { it.id == blockId }
    if (block != null) {
        val builtInRes = distillBuiltInBlockLabelRes(block.key)
        return block.title.ifBlank {
            builtInRes?.let { stringResource(it) } ?: stringResource(R.string.distill_mat_unnamed_block)
        }
    }
    return distillBuiltInBlockLabelRes(blockId)?.let { stringResource(it) }
        ?: stringResource(R.string.distill_mat_unnamed_block)
}

internal fun resolveSelectionBlockName(
    context: Context,
    blockId: String,
    targetBlocks: List<DistillTemplateBlock>,
): String {
    val block = targetBlocks.firstOrNull { it.id == blockId }
    if (block != null) {
        val builtInRes = distillBuiltInBlockLabelRes(block.key)
        return block.title.ifBlank {
            builtInRes?.let { context.getString(it) } ?: context.getString(R.string.distill_mat_unnamed_block)
        }
    }
    return distillBuiltInBlockLabelRes(blockId)?.let { context.getString(it) }
        ?: context.getString(R.string.distill_mat_unnamed_block)
}

@StringRes
internal fun distillSelectionModeLabelRes(mode: String): Int = when (mode) {
    DistillSelectionService.MODE_ASSIGNED -> R.string.distill_selection_mode_assigned
    DistillSelectionService.MODE_SEPARATE -> R.string.distill_selection_mode_separate
    else -> R.string.distill_selection_mode_combined
}

@StringRes
internal fun distillSelectionStatusLabelRes(status: DistillSelectionStatus): Int = when (status) {
    DistillSelectionStatus.RUNNING -> R.string.distill_selection_status_running
    DistillSelectionStatus.PAUSING -> R.string.distill_selection_status_pausing
    DistillSelectionStatus.PAUSED -> R.string.distill_selection_status_paused
    DistillSelectionStatus.STOPPING -> R.string.distill_selection_status_stopping
    DistillSelectionStatus.STOPPED -> R.string.distill_selection_status_stopped
    DistillSelectionStatus.AWAITING_REVIEW -> R.string.distill_selection_status_awaiting_review
    DistillSelectionStatus.NEEDS_VERIFICATION -> R.string.distill_selection_status_needs_verification
    DistillSelectionStatus.NEEDS_INPUT -> R.string.distill_selection_status_needs_input
    DistillSelectionStatus.READY -> R.string.distill_selection_status_ready
    DistillSelectionStatus.HANDING_OFF -> R.string.distill_selection_status_handing_off
    DistillSelectionStatus.HANDED_OFF -> R.string.distill_selection_status_handed_off
    DistillSelectionStatus.FAILED -> R.string.distill_selection_status_failed
}

@StringRes
internal fun distillSelectionPhaseLabelRes(phase: DistillSelectionPhase): Int = when (phase) {
    DistillSelectionPhase.SEARCHING -> R.string.distill_selection_phase_searching
    DistillSelectionPhase.REVIEWING -> R.string.distill_selection_phase_reviewing
    DistillSelectionPhase.READING -> R.string.distill_selection_phase_reading
    DistillSelectionPhase.FOLLOWUP_SEARCH -> R.string.distill_selection_phase_followup_search
    DistillSelectionPhase.FINALIZING -> R.string.distill_selection_phase_finalizing
    DistillSelectionPhase.DONE -> R.string.distill_selection_phase_done
}

@StringRes
internal fun distillSelectionOriginLabelRes(origin: DistillSelectionCandidateOrigin): Int = when (origin) {
    DistillSelectionCandidateOrigin.SEARCH -> R.string.distill_selection_origin_search
    DistillSelectionCandidateOrigin.FOLLOWUP_SEARCH -> R.string.distill_selection_origin_followup
    DistillSelectionCandidateOrigin.EXPAND -> R.string.distill_selection_origin_expand
    DistillSelectionCandidateOrigin.MANUAL_FOCUS -> R.string.distill_selection_origin_manual_focus
    DistillSelectionCandidateOrigin.MANUAL_ADDED -> R.string.distill_selection_origin_manual_added
}

@StringRes
internal fun distillSelectionUnconfirmedKindLabelRes(kind: DistillSelectionUnconfirmedKind): Int = when (kind) {
    DistillSelectionUnconfirmedKind.SEARCH_BATCH -> R.string.distill_selection_unconfirmed_kind_search_batch
    DistillSelectionUnconfirmedKind.SEARCH_CLARIFY -> R.string.distill_selection_unconfirmed_kind_search_clarify
    DistillSelectionUnconfirmedKind.DISTILL_TURN -> R.string.distill_selection_unconfirmed_kind_distill_turn
}

@StringRes
internal fun distillSelectionStaleReasonLabelRes(reason: DistillSelectionStaleReason): Int = when (reason) {
    DistillSelectionStaleReason.MISSING -> R.string.distill_selection_stale_missing
    DistillSelectionStaleReason.INACTIVE -> R.string.distill_selection_stale_inactive
    DistillSelectionStaleReason.REVISION_CHANGED -> R.string.distill_selection_stale_revision
    DistillSelectionStaleReason.ALLOWED_CHANGED -> R.string.distill_selection_stale_allowed
    DistillSelectionStaleReason.EXCLUDED_CHANGED -> R.string.distill_selection_stale_excluded
    DistillSelectionStaleReason.PURPOSE_CHANGED -> R.string.distill_selection_stale_purpose
    DistillSelectionStaleReason.TEXT_UNAVAILABLE -> R.string.distill_selection_stale_text_unavailable
}

@StringRes
internal fun distillSelectionErrorLabelRes(errorCode: String?): Int = when (errorCode) {
    DistillSelectionErrorCodes.WORK_NOT_FOUND -> R.string.distill_selection_error_work_not_found
    DistillSelectionErrorCodes.SELECTION_ALREADY_ACTIVE -> R.string.distill_selection_error_already_active
    DistillSelectionErrorCodes.EMPTY_QUERY -> R.string.distill_selection_error_empty_query
    DistillSelectionErrorCodes.INVALID_MATERIAL_MODE -> R.string.distill_selection_error_invalid_mode
    DistillSelectionErrorCodes.SEQ_CONFLICT -> R.string.distill_selection_error_seq_conflict
    DistillSelectionErrorCodes.INVALID_STATE -> R.string.distill_selection_error_invalid_state
    DistillSelectionErrorCodes.CANDIDATE_NOT_FOUND -> R.string.distill_selection_error_candidate_not_found
    DistillSelectionErrorCodes.RANGE_OUTSIDE_ALLOWED -> R.string.distill_selection_error_range_outside_allowed
    DistillSelectionErrorCodes.INVALID_SELECTOR_RESPONSE -> R.string.distill_selection_error_invalid_selector_response
    DistillSelectionErrorCodes.INVALID_DISTILL_RESPONSE -> R.string.distill_selection_error_invalid_distill_response
    DistillSelectionErrorCodes.NO_USABLE_TEXT -> R.string.distill_selection_error_no_usable_text
    DistillSelectionErrorCodes.UNCONFIRMED_STEP_PENDING -> R.string.distill_selection_error_unconfirmed_pending
    DistillSelectionErrorCodes.HANDOFF_FAILED -> R.string.distill_selection_error_handoff_failed
    else -> distillJobErrorLabelRes(errorCode)
}

internal fun distillSelectionErrorMessage(
    context: Context,
    errorCode: String?,
    httpStatus: Int? = null,
): String {
    val base = context.getString(distillSelectionErrorLabelRes(errorCode))
    return if (httpStatus != null && errorCode == DistillErrorCodes.HTTP_ERROR) {
        "$base (HTTP $httpStatus)"
    } else {
        base
    }
}

internal fun isSelectionModelError(errorCode: String?): Boolean = when (errorCode) {
    DistillErrorCodes.NO_MODEL,
    DistillErrorCodes.MODEL_UNAVAILABLE,
    DistillErrorCodes.PROVIDER_DISABLED,
    DistillErrorCodes.SIWC_PHONE_CHAT_ONLY,
    DistillErrorCodes.SPEND_LIMIT_REACHED,
    DistillErrorCodes.AUTH_FAILED,
    DistillErrorCodes.CLI_ENV_UNBOUND,
    DistillErrorCodes.CLI_AUTH_REQUIRED,
    -> true
    else -> false
}

internal fun formatSelectionModelLabel(
    context: Context,
    selection: DistillModelSelection?,
): String {
    if (selection == null) return context.getString(R.string.distill_selection_model_unresolved)
    val joined = listOfNotNull(
        selection.providerName?.takeIf { it.isNotBlank() },
        selection.modelName?.takeIf { it.isNotBlank() },
        selection.thinkingEffort?.takeIf { it.isNotBlank() },
    ).joinToString(" · ")
    return joined.ifBlank { context.getString(R.string.distill_selection_model_unresolved) }
}

internal fun formatSelectionUsage(
    context: Context,
    usage: DistillJobUsage,
): String {
    val fmt = NumberFormat.getIntegerInstance()
    val total = usage.totalTokens
    val prompt = usage.promptTokens
    val completion = usage.completionTokens
    if (total == null && prompt == null && completion == null) {
        return context.getString(R.string.distill_selection_trace_no_data)
    }
    val parts = buildList {
        prompt?.let { add(context.getString(R.string.distill_job_usage_in, fmt.format(it))) }
        completion?.let { add(context.getString(R.string.distill_job_usage_out, fmt.format(it))) }
        usage.cachedTokens?.takeIf { it > 0L }?.let {
            add(context.getString(R.string.distill_job_usage_cached, fmt.format(it)))
        }
        total?.let { add(context.getString(R.string.distill_job_usage_total, fmt.format(it))) }
    }
    return parts.joinToString(" · ")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DistillAiSelectionSetupPanel(
    materials: List<DistillMaterial>,
    materialMode: String,
    targetBlocks: List<DistillTemplateBlock>,
    extractionModel: DistillModelSelection?,
    settings: Settings,
    existingAttentionWork: DistillSelectionState?,
    recentWorks: List<DistillSelectionState>,
    generalQuery: String,
    onGeneralQueryChange: (String) -> Unit,
    blockQueries: Map<String, String>,
    onBlockQueryChange: (blockId: String, value: String) -> Unit,
    useCustomSelectorModel: Boolean,
    onUseCustomSelectorModelChange: (Boolean) -> Unit,
    customSelectorModel: DistillModelSelection?,
    onCustomSelectorModelChange: (DistillModelSelection?) -> Unit,
    distillModelOverride: DistillModelSelection?,
    onDistillModelOverrideChange: (DistillModelSelection?) -> Unit,
    reviewMode: DistillSelectionReviewMode,
    onReviewModeChange: (DistillSelectionReviewMode) -> Unit,
    autoHandoff: Boolean,
    onAutoHandoffChange: (Boolean) -> Unit,
    includeManualFocus: Boolean,
    onIncludeManualFocusChange: (Boolean) -> Unit,
    preview: DistillSelectionPreview?,
    previewLoading: Boolean,
    onRefreshPreview: () -> Unit,
    starting: Boolean,
    onStart: () -> Unit,
    onOpenWork: (String) -> Unit,
    onOpenProviders: () -> Unit,
    onShowBlockedHint: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val imeVisible = WindowInsets.isImeVisible
    val targetBlockIdSet = remember(targetBlocks) { targetBlocks.mapTo(HashSet()) { it.id } }
    val focusSummary = remember(materials, materialMode, targetBlocks) {
        computeManualFocusSummary(materials, materialMode, targetBlocks)
    }
    var blockQueriesExpanded by remember {
        mutableStateOf(blockQueries.values.any { it.isNotBlank() })
    }
    var distillModelPickerExpanded by remember { mutableStateOf(false) }

    val hasAnyQuery = generalQuery.isNotBlank() || blockQueries.values.any { it.isNotBlank() }
    val isAssigned = materialMode == DistillSelectionService.MODE_ASSIGNED
    val assignedMaterialsCount = remember(materials, materialMode, targetBlockIdSet) {
        if (!isAssigned) materials.size
        else materials.count { isAssignedToTargets(it.blockIds, targetBlockIdSet) }
    }
    val blockedReason = when {
        materials.isEmpty() -> stringResource(R.string.distill_job_error_empty_source)
        isAssigned && assignedMaterialsCount == 0 -> stringResource(R.string.distill_mat_assigned_empty_hint)
        !hasAnyQuery -> stringResource(R.string.distill_selection_query_required_hint)
        preview?.validationErrorCode != null ->
            distillSelectionErrorMessage(context, preview.validationErrorCode)
        else -> null
    }
    val canStart = !starting && blockedReason == null

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("distill_selection_setup_panel"),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AppSpacing.md, vertical = AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
        // Active / attention-requiring task alert
        if (existingAttentionWork != null) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.InformationCircle,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Text(
                        text = stringResource(
                            R.string.distill_selection_active_exists_title,
                            stringResource(distillSelectionStatusLabelRes(existingAttentionWork.status)),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = { onOpenWork(existingAttentionWork.workId) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(stringResource(R.string.distill_selection_active_exists_action))
                    }
                }
            }
        }

        // Recent selection works quick switcher
        if (recentWorks.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.distill_selection_history_count, recentWorks.size),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    recentWorks.take(4).forEach { item ->
                        val statusLabel = stringResource(distillSelectionStatusLabelRes(item.status))
                        val label = buildString {
                            append(statusLabel)
                            if (item.generalQuery.isNotBlank()) {
                                append(" · ")
                                append(item.generalQuery.take(18))
                                if (item.generalQuery.length > 18) append("…")
                            }
                        }
                        CliChoiceChip(
                            label = label,
                            selected = false,
                            onClick = { onOpenWork(item.workId) },
                        )
                    }
                }
            }
        }

        // 1. Search requirements (general + optional per-block)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_selection_query_section),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                OutlinedTextField(
                    value = generalQuery,
                    onValueChange = onGeneralQueryChange,
                    label = { Text(stringResource(R.string.distill_selection_general_query_label)) },
                    placeholder = { Text(stringResource(R.string.distill_selection_general_query_hint)) },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("distill_selection_general_query"),
                )
                if (!hasAnyQuery) {
                    Text(
                        text = stringResource(R.string.distill_selection_query_required_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (targetBlocks.isNotEmpty()) {
                    val filledCount = targetBlocks.count { !blockQueries[it.id].isNullOrBlank() }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { blockQueriesExpanded = !blockQueriesExpanded }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(
                                R.string.distill_selection_block_queries_toggle,
                                if (filledCount > 0) filledCount else targetBlocks.size,
                            ),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Icon(
                            imageVector = if (blockQueriesExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (blockQueriesExpanded) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            targetBlocks.forEach { block ->
                                val blockName = selectionBlockDisplayName(block.id, targetBlocks)
                                OutlinedTextField(
                                    value = blockQueries[block.id].orEmpty(),
                                    onValueChange = { onBlockQueryChange(block.id, it) },
                                    label = { Text(blockName) },
                                    placeholder = {
                                        Text(
                                            stringResource(
                                                R.string.distill_selection_block_query_hint,
                                                blockName,
                                            ),
                                        )
                                    },
                                    minLines = 1,
                                    maxLines = 3,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("distill_selection_block_query_${block.id}"),
                                )
                            }
                        }
                    }
                }
            }
        }

        // 2. Two-stage models (Stage 1 selector + Stage 2 reading & extraction)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_selection_models_section),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )

                // Stage 1: Selector model
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.distill_selection_selector_model_label),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CliChoiceChip(
                            label = stringResource(R.string.distill_selection_model_follow_extract),
                            selected = !useCustomSelectorModel,
                            onClick = { onUseCustomSelectorModelChange(false) },
                            modifier = Modifier.testTag("distill_selection_selector_follow"),
                        )
                        CliChoiceChip(
                            label = stringResource(R.string.distill_selection_model_custom),
                            selected = useCustomSelectorModel,
                            onClick = { onUseCustomSelectorModelChange(true) },
                            modifier = Modifier.testTag("distill_selection_selector_custom"),
                        )
                    }
                    if (useCustomSelectorModel) {
                        SourceModelPickerContent(
                            settings = settings,
                            selection = customSelectorModel,
                            configDefault = distillModelOverride ?: extractionModel,
                            isSettingsDefaultMode = false,
                            onSelectionChange = onCustomSelectorModelChange,
                            onOpenProviders = onOpenProviders,
                            inlineInSheet = true,
                        )
                    } else {
                        val effectiveModel = preview?.selectorModel ?: distillModelOverride ?: extractionModel
                        Text(
                            text = formatSelectionModelLabel(context, effectiveModel),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                HorizontalDivider()

                // Stage 2: Reading & extraction model
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { distillModelPickerExpanded = !distillModelPickerExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.distill_selection_distill_model_label),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = formatSelectionModelLabel(
                                    context,
                                    preview?.distillModel ?: distillModelOverride ?: extractionModel,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TextButton(
                            onClick = { distillModelPickerExpanded = !distillModelPickerExpanded },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(stringResource(R.string.distill_selection_change_model))
                        }
                    }
                    if (distillModelPickerExpanded) {
                        SourceModelPickerContent(
                            settings = settings,
                            selection = distillModelOverride,
                            configDefault = extractionModel,
                            isSettingsDefaultMode = false,
                            onSelectionChange = onDistillModelOverrideChange,
                            onOpenProviders = onOpenProviders,
                            inlineInSheet = true,
                        )
                    }
                }
            }
        }

        // 3. Review policy (3 modes) + Auto handoff + Manual focus
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_selection_review_section),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )

                val reviewEnabled = reviewMode != DistillSelectionReviewMode.AUTO
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_selection_review_switch),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = stringResource(
                                when (reviewMode) {
                                    DistillSelectionReviewMode.AUTO -> R.string.distill_selection_review_auto_desc
                                    DistillSelectionReviewMode.FIRST_ONLY -> R.string.distill_selection_review_first_only_desc
                                    DistillSelectionReviewMode.EVERY_TIME -> R.string.distill_selection_review_every_time_desc
                                },
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = reviewEnabled,
                        onCheckedChange = { enabled ->
                            onReviewModeChange(
                                if (enabled) DistillSelectionReviewMode.FIRST_ONLY
                                else DistillSelectionReviewMode.AUTO,
                            )
                        },
                        size = SwitchSize.Small,
                        contentDescription = stringResource(R.string.distill_selection_review_switch),
                        modifier = Modifier.testTag("distill_selection_review_switch"),
                    )
                }

                if (reviewEnabled) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CliChoiceChip(
                            label = stringResource(R.string.distill_selection_review_first_only),
                            selected = reviewMode == DistillSelectionReviewMode.FIRST_ONLY,
                            onClick = { onReviewModeChange(DistillSelectionReviewMode.FIRST_ONLY) },
                            modifier = Modifier.testTag("distill_selection_review_first_only"),
                        )
                        CliChoiceChip(
                            label = stringResource(R.string.distill_selection_review_every_time),
                            selected = reviewMode == DistillSelectionReviewMode.EVERY_TIME,
                            onClick = { onReviewModeChange(DistillSelectionReviewMode.EVERY_TIME) },
                            modifier = Modifier.testTag("distill_selection_review_every_time"),
                        )
                    }
                }

                HorizontalDivider()

                // Auto handoff switch
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_selection_auto_handoff_switch),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = stringResource(R.string.distill_selection_auto_handoff_desc),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = autoHandoff,
                        onCheckedChange = onAutoHandoffChange,
                        size = SwitchSize.Small,
                        contentDescription = stringResource(R.string.distill_selection_auto_handoff_switch),
                        modifier = Modifier.testTag("distill_selection_auto_handoff_switch"),
                    )
                }

                // Manual focus passages switch (only meaningful when eligible materials have manual focus ranges)
                if (focusSummary.rangeCount > 0) {
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.distill_selection_focus_switch,
                                    focusSummary.rangeCount,
                                    formatBookChars(context, focusSummary.totalChars),
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = stringResource(R.string.distill_selection_focus_desc),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = includeManualFocus,
                            onCheckedChange = onIncludeManualFocusChange,
                            size = SwitchSize.Small,
                            contentDescription = stringResource(
                                R.string.distill_selection_focus_switch,
                                focusSummary.rangeCount,
                                formatBookChars(context, focusSummary.totalChars),
                            ),
                            modifier = Modifier.testTag("distill_selection_focus_switch"),
                        )
                    }
                }
            }
        }

        // 4. Pre-launch summary & destination / scope / assigned-mode empty-set check
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.distill_selection_preview_section),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    TextButton(
                        onClick = onRefreshPreview,
                        enabled = !previewLoading,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Refresh01,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = stringResource(R.string.distill_selection_refresh),
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }

                if (previewLoading && preview == null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Text(
                            text = stringResource(R.string.distill_selection_preview_loading),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else if (preview != null) {
                    // Explicit disclosure of where Stage 1 search and Stage 2 reading/extraction are sent
                    val selectorDest = formatSelectionModelLabel(context, preview.selectorModel)
                    val distillDest = formatSelectionModelLabel(context, preview.distillModel)
                    Text(
                        text = stringResource(R.string.distill_selection_preview_selector_to, selectorDest),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (preview.selectorModelReady) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                    Text(
                        text = stringResource(R.string.distill_selection_preview_distill_to, distillDest),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (preview.distillModelReady) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )

                    HorizontalDivider()

                    // Per-source searchable scope; in assigned mode, empty blockIds are never sent
                    preview.sources.forEach { src ->
                        val unassignedInAssignedMode = isAssigned && !isAssignedToTargets(src.blockIds, targetBlockIdSet)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = if (unassignedInAssignedMode) {
                                    "${src.title} · ${stringResource(R.string.distill_mat_assigned_none_on_material)}"
                                } else {
                                    stringResource(
                                        R.string.distill_selection_preview_source_row,
                                        src.title,
                                        formatBookChars(context, src.allowedChars),
                                    )
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (unassignedInAssignedMode || !src.textAvailable) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val badges = buildList {
                                if (!src.textAvailable) {
                                    add(stringResource(R.string.distill_selection_preview_source_missing_text))
                                }
                                if (src.excludedRangeCount > 0) {
                                    add(stringResource(R.string.distill_selection_preview_source_excluded, src.excludedRangeCount))
                                }
                                if (!unassignedInAssignedMode && src.focusChars > 0) {
                                    add(
                                        stringResource(
                                            R.string.distill_selection_preview_source_focus,
                                            formatBookChars(context, src.focusChars),
                                        ),
                                    )
                                }
                                if (isAssigned && !unassignedInAssignedMode) {
                                    val blockLabels = src.blockIds
                                        .filter { targetBlockIdSet.isEmpty() || it in targetBlockIdSet }
                                        .map { resolveSelectionBlockName(context, it, targetBlocks) }
                                    if (blockLabels.isNotEmpty()) {
                                        add(blockLabels.joinToString("、"))
                                    }
                                }
                            }
                            if (badges.isNotEmpty()) {
                                Text(
                                    text = badges.joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (!src.textAvailable) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                    }

                    // Uncovered blocks in assigned mode
                    if (isAssigned && preview.uncoveredBlockIds.isNotEmpty()) {
                        val names = preview.uncoveredBlockIds.joinToString("、") {
                            resolveSelectionBlockName(context, it, targetBlocks)
                        }
                        Text(
                            text = stringResource(R.string.distill_selection_preview_uncovered_blocks, names),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    // Validation error banner (never hides empty query, stale ranges, missing model, etc.)
                    val errorToDisplay = when {
                        isAssigned && assignedMaterialsCount == 0 ->
                            stringResource(R.string.distill_mat_assigned_empty_hint)
                        preview.validationErrorCode != null &&
                            preview.validationErrorCode != DistillSelectionErrorCodes.EMPTY_QUERY ->
                            distillSelectionErrorMessage(context, preview.validationErrorCode)
                        else -> null
                    }
                    if (errorToDisplay != null) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Alert02,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.error,
                                )
                                Text(
                                    text = errorToDisplay,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
        }
        }

        // Fixed bottom action bar so start button remains reachable above soft keyboard
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.md, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (imeVisible) {
                TextButton(
                    onClick = { keyboardController?.hide() },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_mat_hide_keyboard),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            Button(
                onClick = {
                    if (canStart) {
                        keyboardController?.hide()
                        onStart()
                    } else if (!starting && blockedReason != null) {
                        onShowBlockedHint?.invoke(blockedReason)
                    }
                },
                enabled = !starting,
                modifier = Modifier
                    .weight(1f)
                    .alpha(if (canStart || starting) 1f else 0.52f)
                    .testTag("distill_selection_start_button"),
            ) {
                if (starting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                } else {
                    Icon(
                        imageVector = HugeIcons.Sparkles,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Text(
                    text = stringResource(
                        if (starting) R.string.distill_selection_starting
                        else R.string.distill_selection_start_button,
                    ),
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
        }
    }
}

package me.rerere.rikkihub.ui.pages.distill

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.distill.DistillAdjustmentErrorCodes
import me.rerere.rikkihub.data.distill.DistillAdjustmentPreview
import me.rerere.rikkihub.data.distill.DistillAdjustmentSourceStatus
import me.rerere.rikkihub.data.distill.DistillAdjustmentStartRequest
import me.rerere.rikkihub.data.distill.DistillAdjustmentStartResult
import me.rerere.rikkihub.data.distill.DistillAdjustmentWork
import me.rerere.rikkihub.data.distill.DistillAdjustmentWorkStatus
import me.rerere.rikkihub.data.distill.DistillBlockSelection
import me.rerere.rikkihub.data.distill.DistillCandidate
import me.rerere.rikkihub.data.distill.DistillCandidateScopeMode
import me.rerere.rikkihub.data.distill.DistillCandidateSourceMode
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import kotlin.uuid.Uuid

internal data class DistillAdjustSheetRequest(
    val style: DistillStyleDetail,
    val scopeMode: DistillCandidateScopeMode,
    val selection: DistillBlockSelection? = null,
    val initialTargetBlockIds: List<String> = emptyList(),
    val sourceCandidate: DistillCandidate? = null,
)

/**
 * Compact AI Adjustment bottom sheet supporting selection, single/multi-block, whole-style, and
 * frozen candidate continue-adjust flows with thumb-reachable confirmation above the soft keyboard.
 */
@Composable
internal fun DistillAdjustSheet(
    request: DistillAdjustSheetRequest,
    onPreview: suspend (DistillAdjustmentStartRequest) -> DistillAdjustmentPreview,
    onStart: suspend (DistillAdjustmentStartRequest) -> DistillAdjustmentStartResult,
    onOpenSource: () -> Unit,
    onStarted: (DistillAdjustmentWork) -> Unit,
    onError: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val settings = LocalSettings.current
    val navController = LocalNavController.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()

    var scopeMode by remember(request) { mutableStateOf(request.scopeMode) }
    var sourceMode by remember(request) { mutableStateOf(DistillCandidateSourceMode.AUTO) }
    val instructionDraftKey = "adjust:${request.style.id}"
    var instruction by remember(request) { mutableStateOf(SheetInputDrafts.get(instructionDraftKey)[""].orEmpty()) }
    var modelOverride by remember(request) { mutableStateOf<DistillModelSelection?>(null) }
    var showModelPicker by remember(request) { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<DistillAdjustmentPreview?>(null) }
    var previewLoading by remember { mutableStateOf(false) }

    val selectedBlockIds = remember(request) {
        mutableStateListOf<String>().apply {
            if (request.initialTargetBlockIds.isNotEmpty()) {
                addAll(request.initialTargetBlockIds)
            } else {
                addAll(request.style.blocks.filter { it.enabled }.map { it.id })
            }
        }
    }
    val lockedBlockIds = remember(request) {
        mutableStateListOf<String>().apply {
            request.sourceCandidate?.adjustmentMeta?.lockedBlockIds?.let { addAll(it) }
        }
    }

    fun buildStartRequest(instructionText: String): DistillAdjustmentStartRequest {
        val blocks = request.style.blocks
        val expectedRevs = if (request.sourceCandidate == null) {
            blocks.associate { it.id to it.revision }
        } else {
            emptyMap()
        }
        return DistillAdjustmentStartRequest(
            operationId = Uuid.random().toString(),
            styleId = request.style.id,
            baseStyleRevision = request.style.revision,
            scopeMode = scopeMode,
            targetBlockIds = if (scopeMode == DistillCandidateScopeMode.SELECTION) emptyList() else selectedBlockIds.toList(),
            selection = if (scopeMode == DistillCandidateScopeMode.SELECTION) request.selection else null,
            lockedBlockIds = lockedBlockIds.toList(),
            instruction = instructionText,
            sourceMode = sourceMode,
            sourceCandidateId = request.sourceCandidate?.id,
            expectedSourceCandidateRevision = request.sourceCandidate?.revision,
            modelSelection = modelOverride,
            expectedBlockRevisions = expectedRevs,
        )
    }

    // Preview does NOT depend on instruction text, preventing UI flicker on every keystroke.
    val previewRequest = remember(
        request,
        scopeMode,
        sourceMode,
        selectedBlockIds.toList(),
        lockedBlockIds.toList(),
        modelOverride,
    ) {
        buildStartRequest(instructionText = "")
    }
    LaunchedEffect(previewRequest) {
        previewLoading = true
        try {
            preview = onPreview(previewRequest)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Keep prior preview visible instead of blanking out abruptly.
        } finally {
            previewLoading = false
        }
    }

    val emptyInstructionErr = stringResource(R.string.distill_adjust_err_empty_instruction)
    val previewPendingHint = stringResource(R.string.distill_adjust_preview_pending_hint)
    val noTargetsHint = stringResource(R.string.distill_adjust_no_targets_hint)
    val failedErr = stringResource(R.string.distill_adjust_failed)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.86f)
                .navigationBarsPadding()
                .imePadding()
                .testTag("distill_adjust_sheet"),
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(18.dp))
                Text(
                    text = stringResource(R.string.distill_adjust_title),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(36.dp).testTag("distill_adjust_close"),
                ) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), modifier = Modifier.size(18.dp))
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = AppSpacing.sm, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (request.sourceCandidate != null) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ) {
                        Text(
                            text = stringResource(R.string.distill_adjust_from_candidate_badge),
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }

                // Scope selector (Selection shown only when an actual selection was provided)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (request.selection != null && !request.selection.isCollapsed) {
                        CliChoiceChip(
                            label = stringResource(R.string.distill_adjust_scope_selection),
                            selected = scopeMode == DistillCandidateScopeMode.SELECTION,
                            onClick = { scopeMode = DistillCandidateScopeMode.SELECTION },
                        )
                    }
                    CliChoiceChip(
                        label = stringResource(R.string.distill_adjust_scope_block),
                        selected = scopeMode == DistillCandidateScopeMode.BLOCK,
                        onClick = { scopeMode = DistillCandidateScopeMode.BLOCK },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_adjust_scope_full),
                        selected = scopeMode == DistillCandidateScopeMode.FULL,
                        onClick = { scopeMode = DistillCandidateScopeMode.FULL },
                    )
                }

                // Instruction input (kept near top so keyboard never obscures it)
                OutlinedTextField(
                    value = instruction,
                    onValueChange = {
                        instruction = it
                        SheetInputDrafts.put(instructionDraftKey, mapOf("" to it))
                    },
                    label = { Text(stringResource(R.string.distill_adjust_instruction_label)) },
                    placeholder = { Text(stringResource(R.string.distill_adjust_instruction_hint)) },
                    minLines = 2,
                    maxLines = 5,
                    enabled = !submitting,
                    modifier = Modifier.fillMaxWidth().testTag("distill_adjust_instruction"),
                )

                // Targets preview (selection segments or block list with Lock toggles)
                if (scopeMode == DistillCandidateScopeMode.SELECTION) {
                    val segs = preview?.targets.orEmpty()
                    if (segs.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.distill_adjust_targets_count, segs.size),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        segs.forEach { seg ->
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.small),
                            ) {
                                Column(
                                    modifier = Modifier.padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Text(
                                        text = "#${seg.part} · ${seg.blockTitle}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        text = seg.editableText,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Text(
                        text = stringResource(R.string.distill_adjust_locked_blocks),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        request.style.blocks.forEach { block ->
                            val isLocked = block.id in lockedBlockIds
                            val isSelected = if (scopeMode == DistillCandidateScopeMode.BLOCK) {
                                block.id in selectedBlockIds
                            } else {
                                block.enabled
                            }
                            val fallbackLabel = distillBuiltInBlockLabelRes(block.key)?.let { stringResource(it) }.orEmpty()
                            val label = block.toReadableLabel(fallbackLabel)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.small)
                                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                    .clickable(enabled = scopeMode == DistillCandidateScopeMode.BLOCK && !isLocked) {
                                        if (block.id in selectedBlockIds) selectedBlockIds.remove(block.id)
                                        else selectedBlockIds.add(block.id)
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (scopeMode == DistillCandidateScopeMode.BLOCK) {
                                    Checkbox(
                                        checked = isSelected && !isLocked,
                                        onCheckedChange = { checked ->
                                            if (checked) {
                                                lockedBlockIds.remove(block.id)
                                                if (block.id !in selectedBlockIds) selectedBlockIds.add(block.id)
                                            } else {
                                                selectedBlockIds.remove(block.id)
                                            }
                                        },
                                        enabled = !isLocked,
                                    )
                                }
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                CliChoiceChip(
                                    label = stringResource(
                                        if (isLocked) R.string.distill_adjust_locked_badge
                                        else R.string.distill_adjust_lock_toggle,
                                    ),
                                    selected = isLocked,
                                    onClick = {
                                        if (isLocked) lockedBlockIds.remove(block.id)
                                        else lockedBlockIds.add(block.id)
                                    },
                                )
                            }
                        }
                    }
                }

                // Original-text reference mode
                Text(
                    text = stringResource(R.string.distill_adjust_source_mode_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_adjust_source_auto),
                        selected = sourceMode == DistillCandidateSourceMode.AUTO,
                        onClick = { sourceMode = DistillCandidateSourceMode.AUTO },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_adjust_source_prompt_only),
                        selected = sourceMode == DistillCandidateSourceMode.PROMPT_ONLY,
                        onClick = { sourceMode = DistillCandidateSourceMode.PROMPT_ONLY },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_adjust_source_with_source),
                        selected = sourceMode == DistillCandidateSourceMode.WITH_SOURCE,
                        onClick = { sourceMode = DistillCandidateSourceMode.WITH_SOURCE },
                    )
                }
                Text(
                    text = stringResource(
                        when (sourceMode) {
                            DistillCandidateSourceMode.AUTO -> R.string.distill_adjust_source_auto_hint
                            DistillCandidateSourceMode.PROMPT_ONLY -> R.string.distill_adjust_source_prompt_only_hint
                            DistillCandidateSourceMode.WITH_SOURCE -> R.string.distill_adjust_source_with_source_hint
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // Model & in-place model switcher + source preview summary
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val activeSelection = modelOverride ?: preview?.modelSelection
                    val modelName = activeSelection?.modelName?.takeIf { it.isNotBlank() }
                        ?: activeSelection?.modelId
                    Text(
                        text = if (!modelName.isNullOrBlank()) {
                            stringResource(R.string.distill_adjust_model_label, modelName)
                        } else {
                            stringResource(R.string.distill_trial_model_default_summary)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (previewLoading) {
                        Text(
                            text = stringResource(R.string.distill_adjust_updating_preview),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    TextButton(
                        onClick = { showModelPicker = !showModelPicker },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp).testTag("distill_adjust_change_model"),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_adjust_model_change),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
                if (showModelPicker) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(0.65.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f), MaterialTheme.shapes.small),
                    ) {
                        Column(modifier = Modifier.padding(8.dp)) {
                            SourceModelPickerContent(
                                settings = settings,
                                selection = modelOverride,
                                configDefault = preview?.modelSelection,
                                isSettingsDefaultMode = false,
                                inlineInSheet = true,
                                startModelListExpanded = true,
                                onSelectionChange = { next ->
                                    modelOverride = next
                                    showModelPicker = false
                                },
                                onOpenProviders = {
                                    onDismiss()
                                    navController.navigate(Screen.SettingProvider)
                                },
                            )
                        }
                    }
                }

                preview?.let { pv ->
                    pv.sources.forEach { src ->
                        val isIssue = src.status != DistillAdjustmentSourceStatus.READY
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = if (isIssue) MaterialTheme.colorScheme.errorContainer
                            else MaterialTheme.colorScheme.surfaceContainerLow,
                            contentColor = if (isIssue) MaterialTheme.colorScheme.onErrorContainer
                            else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = if (!isIssue) {
                                        stringResource(R.string.distill_adjust_source_ready, src.title, src.rangeSummary)
                                    } else {
                                        val msgRes = when (src.status) {
                                            DistillAdjustmentSourceStatus.RANGES_NEED_REVIEW -> R.string.distill_adjust_source_needs_review
                                            DistillAdjustmentSourceStatus.TEXT_UNAVAILABLE -> R.string.distill_adjust_source_text_unavailable
                                            DistillAdjustmentSourceStatus.DELETED -> R.string.distill_adjust_source_deleted
                                            else -> R.string.distill_adjust_source_no_scope
                                        }
                                        "${src.title} · ${stringResource(msgRes)}"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                if (isIssue) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(
                                            onClick = {
                                                onDismiss()
                                                onOpenSource()
                                            },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                            modifier = Modifier.height(28.dp),
                                        ) {
                                            Text(stringResource(R.string.distill_adjust_open_source))
                                        }
                                        TextButton(
                                            onClick = { sourceMode = DistillCandidateSourceMode.PROMPT_ONLY },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                            modifier = Modifier.height(28.dp),
                                        ) {
                                            Text(stringResource(R.string.distill_adjust_switch_prompt_only))
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (pv.blockingErrorCode != null) {
                        val errText = resolveAdjustErrorMessage(context, pv.blockingErrorCode)
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(HugeIcons.Alert02, null, modifier = Modifier.size(16.dp))
                                Text(text = errText, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                if (pv.canFallbackPromptOnly) {
                                    TextButton(onClick = { sourceMode = DistillCandidateSourceMode.PROMPT_ONLY }) {
                                        Text(stringResource(R.string.distill_adjust_switch_prompt_only))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            // Thumb-reachable confirmation bar above keyboard (dimmed yet clickable when prerequisites missing)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    enabled = !submitting,
                ) {
                    Text(stringResource(R.string.distill_close))
                }
                Spacer(Modifier.weight(1f))
                val canSubmit = !submitting &&
                    !previewLoading &&
                    instruction.isNotBlank() &&
                    preview?.blockingErrorCode == null &&
                    (preview?.targets?.isNotEmpty() == true)
                Button(
                    onClick = {
                        when {
                            previewLoading -> {
                                onError(previewPendingHint)
                                return@Button
                            }
                            instruction.isBlank() -> {
                                onError(emptyInstructionErr)
                                return@Button
                            }
                            preview?.blockingErrorCode != null -> {
                                onError(resolveAdjustErrorMessage(context, preview?.blockingErrorCode))
                                return@Button
                            }
                            preview?.targets.isNullOrEmpty() -> {
                                onError(noTargetsHint)
                                return@Button
                            }
                        }
                        submitting = true
                        val submitReq = buildStartRequest(instructionText = instruction.trim())
                        scope.launch {
                            try {
                                when (val res = onStart(submitReq)) {
                                    is DistillAdjustmentStartResult.Accepted -> {
                                        SheetInputDrafts.put(instructionDraftKey, emptyMap())
                                        onStarted(res.work)
                                        onDismiss()
                                    }
                                    is DistillAdjustmentStartResult.Rejected -> {
                                        onError(resolveAdjustErrorMessage(context, res.errorCode))
                                    }
                                }
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                onError(failedErr)
                            } finally {
                                submitting = false
                            }
                        }
                    },
                    enabled = !submitting,
                    modifier = Modifier
                        .alpha(if (canSubmit) 1f else 0.45f)
                        .testTag("distill_adjust_confirm"),
                ) {
                    if (submitting) {
                        CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(stringResource(R.string.distill_adjust_start))
                }
            }
        }
    }
}

private fun resolveAdjustErrorMessage(context: Context, code: String?): String {
    val res = when (code) {
        DistillAdjustmentErrorCodes.EMPTY_INSTRUCTION -> R.string.distill_adjust_err_empty_instruction
        DistillAdjustmentErrorCodes.EMPTY_SELECTION -> R.string.distill_job_error_empty_selection
        DistillAdjustmentErrorCodes.BOUNDARY_ONLY_SELECTION -> R.string.distill_adjust_boundary_only
        DistillAdjustmentErrorCodes.NO_TARGET_BLOCKS -> R.string.distill_job_error_no_target_blocks
        DistillAdjustmentErrorCodes.ALL_TARGETS_LOCKED -> R.string.distill_adjust_all_locked
        DistillAdjustmentErrorCodes.BLOCK_REVISION_CONFLICT -> R.string.distill_conflict_title
        DistillAdjustmentErrorCodes.CANDIDATE_NOT_FOUND -> R.string.distill_candidate_empty
        DistillAdjustmentErrorCodes.CANDIDATE_REVISION_CONFLICT -> R.string.distill_candidate_revision_conflict
        DistillAdjustmentErrorCodes.SELECTION_EXPAND_REQUIRED -> R.string.distill_candidate_expand_block
        DistillAdjustmentErrorCodes.SOURCE_NEEDS_REVIEW -> R.string.distill_adjust_source_needs_review
        DistillAdjustmentErrorCodes.SOURCE_TEXT_UNAVAILABLE -> R.string.distill_adjust_source_text_unavailable
        DistillAdjustmentErrorCodes.SOURCE_DELETED -> R.string.distill_adjust_source_deleted
        DistillAdjustmentErrorCodes.NO_RELIABLE_SOURCE_SCOPE -> R.string.distill_adjust_source_no_scope
        DistillAdjustmentErrorCodes.WORK_NOT_FOUND,
        DistillAdjustmentErrorCodes.WORK_NOT_STOPPABLE,
        DistillAdjustmentErrorCodes.WORK_NOT_RETRYABLE,
            -> R.string.distill_adjust_failed
        null, "" -> R.string.distill_adjust_failed
        else -> distillJobErrorLabelRes(code)
    }
    return context.getString(res)
}

/** Compact live banner shown in EditorSection while an AI adjustment is running or needs action. */
@Composable
internal fun DistillAdjustmentStatusBar(
    work: DistillAdjustmentWork,
    onOpenCandidate: (candidateId: String) -> Unit,
    onStop: (workId: String) -> Unit,
    onRetry: (workId: String, nonStream: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var detailsExpanded by remember(work.workId, work.status) { mutableStateOf(false) }

    val isError = work.status == DistillAdjustmentWorkStatus.FAILED ||
        work.status == DistillAdjustmentWorkStatus.NEEDS_VERIFICATION
    val containerColor = when {
        work.status == DistillAdjustmentWorkStatus.COMPLETED -> colors.tertiaryContainer
        isError -> colors.errorContainer
        else -> colors.secondaryContainer
    }
    val contentColor = when {
        work.status == DistillAdjustmentWorkStatus.COMPLETED -> colors.onTertiaryContainer
        isError -> colors.onErrorContainer
        else -> colors.onSecondaryContainer
    }

    val errorReasonText = remember(work.errorCode, work.status, context) {
        if (work.status == DistillAdjustmentWorkStatus.FAILED && !work.errorCode.isNullOrBlank()) {
            resolveAdjustErrorMessage(context, work.errorCode)
        } else null
    }
    val actionHintRes = when {
        work.status == DistillAdjustmentWorkStatus.NEEDS_VERIFICATION ->
            R.string.distill_adjust_err_unverified_action
        work.errorCode == DistillErrorCodes.NO_MODEL ||
            work.errorCode == DistillErrorCodes.PROVIDER_DISABLED ||
            work.errorCode == DistillErrorCodes.RATE_LIMITED ->
            R.string.distill_adjust_err_model_action
        work.status == DistillAdjustmentWorkStatus.FAILED ->
            R.string.distill_adjust_err_network_action
        else -> null
    }

    Surface(
        color = containerColor,
        contentColor = contentColor,
        modifier = Modifier.fillMaxWidth().testTag("distill_adjust_status_bar"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = isError) { detailsExpanded = !detailsExpanded }
                    .padding(horizontal = AppSpacing.sm, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (work.status.isActive) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = contentColor)
                } else {
                    Icon(
                        imageVector = if (isError) HugeIcons.Alert02 else HugeIcons.Sparkles,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                }
                val label = when (work.status) {
                    DistillAdjustmentWorkStatus.QUEUED,
                    DistillAdjustmentWorkStatus.RUNNING,
                    DistillAdjustmentWorkStatus.STOPPING,
                        -> stringResource(R.string.distill_adjust_running)
                    DistillAdjustmentWorkStatus.COMPLETED -> stringResource(R.string.distill_adjust_done_open)
                    DistillAdjustmentWorkStatus.NEEDS_VERIFICATION -> stringResource(R.string.distill_adjust_unverified)
                    DistillAdjustmentWorkStatus.STOPPED -> stringResource(R.string.distill_adjust_stopped)
                    DistillAdjustmentWorkStatus.FAILED -> errorReasonText ?: stringResource(R.string.distill_adjust_failed)
                }
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (isError) {
                    Icon(
                        imageVector = if (detailsExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                    )
                }
                when {
                    work.status.isActive -> {
                        TextButton(
                            onClick = { onStop(work.workId) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp),
                        ) {
                            Text(stringResource(R.string.distill_adjust_stop), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    work.status == DistillAdjustmentWorkStatus.COMPLETED && !work.candidateId.isNullOrBlank() -> {
                        TextButton(
                            onClick = { onOpenCandidate(work.candidateId) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp),
                        ) {
                            Text(stringResource(R.string.distill_candidates), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    work.status.canRetry -> {
                        if (work.canRetryNonStream) {
                            TextButton(
                                onClick = { onRetry(work.workId, true) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.height(26.dp),
                            ) {
                                Text(stringResource(R.string.distill_adjust_retry_non_stream), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        TextButton(
                            onClick = { onRetry(work.workId, false) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp),
                        ) {
                            Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(13.dp))
                            Spacer(Modifier.width(3.dp))
                            Text(stringResource(R.string.distill_adjust_retry), style = MaterialTheme.typography.labelMedium)
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.size(24.dp)) {
                            Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), modifier = Modifier.size(14.dp))
                        }
                    }
                    else -> {
                        IconButton(onClick = onDismiss, modifier = Modifier.size(24.dp)) {
                            Icon(HugeIcons.Cancel01, stringResource(R.string.distill_close), modifier = Modifier.size(14.dp))
                        }
                    }
                }
            }
            if (isError && detailsExpanded && actionHintRes != null) {
                Text(
                    text = stringResource(actionHintRes),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = AppSpacing.sm, end = AppSpacing.sm, bottom = 6.dp),
                )
            }
        }
    }
}

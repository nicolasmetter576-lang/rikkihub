package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.mutableIntStateOf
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Stop
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.distill.DistillBlockKey
import me.rerere.rikkihub.data.distill.DistillConfig
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillFurnaceInputPart
import me.rerere.rikkihub.data.distill.DistillGeneration
import me.rerere.rikkihub.data.distill.DistillModelResolution
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillRepository
import me.rerere.rikkihub.data.distill.DistillSplitBlock
import me.rerere.rikkihub.data.distill.DistillSplitFailure
import me.rerere.rikkihub.data.distill.DistillSplitMode
import me.rerere.rikkihub.data.distill.DistillSplitRequest
import me.rerere.rikkihub.data.distill.DistillSplitSegment
import me.rerere.rikkihub.data.distill.DistillSplitStatus
import me.rerere.rikkihub.data.distill.DistillSplitTarget
import me.rerere.rikkihub.data.distill.DistillTemplateLoader
import me.rerere.rikkihub.data.distill.DistillTextSplitService
import me.rerere.rikkihub.data.distill.assemble
import me.rerere.rikkihub.data.distill.mergeAdjacentSegments
import me.rerere.rikkihub.data.distill.segments
import me.rerere.rikkihub.data.distill.snapSplitOffset
import me.rerere.rikkihub.data.distill.splitSegmentAt
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.Slider
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import org.koin.compose.koinInject
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

private fun defaultBuiltInSplitTargets(): List<DistillSplitTarget> =
    DistillBlockKey.BUILT_IN_KEYS.map { key ->
        DistillSplitTarget(key = key, title = DistillBlockKey.BUILT_IN_TITLES.getValue(key))
    }

private fun distillSplitErrorLabelRes(errorCode: String?): Int = when (errorCode) {
    DistillErrorCodes.OUTPUT_INCOMPLETE -> R.string.distill_split_err_output_incomplete
    else -> distillJobErrorLabelRes(errorCode)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TextSplitSheet(
    text: String,
    onDone: (List<DistillFurnaceInputPart>) -> Unit,
    onDismiss: () -> Unit,
    targets: List<DistillSplitTarget> = emptyList(),
    initialModel: DistillModelSelection? = null,
) {
    val context = LocalContext.current
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val splitService: DistillTextSplitService = koinInject()
    val repository: DistillRepository = koinInject()
    val templateLoader: DistillTemplateLoader = koinInject()
    val settingsStore: SettingsStore = koinInject()

    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val config by remember(repository) { repository.observeConfig() }
        .collectAsStateWithLifecycle(initialValue = DistillConfig())

    var resolvedTargets by remember(targets) {
        mutableStateOf(if (targets.isNotEmpty()) targets else defaultBuiltInSplitTargets())
    }
    LaunchedEffect(targets, config.defaultTemplateId) {
        if (targets.isNotEmpty()) {
            resolvedTargets = targets
            return@LaunchedEffect
        }
        val template = withContext(Dispatchers.IO) {
            val id = config.defaultTemplateId
            templateLoader.loadBuiltIns().findById(id) ?: repository.getUserTemplate(id)
        }
        val enabled = template?.blocks
            ?.filter { it.enabled && it.title.isNotBlank() }
            ?.map { DistillSplitTarget(key = it.key, title = it.title.trim()) }
            .orEmpty()
        if (enabled.isNotEmpty()) {
            resolvedTargets = enabled
        }
    }

    var mode by remember { mutableStateOf(DistillSplitMode.CLASSIFY) }
    var modelOverride by remember(initialModel) { mutableStateOf(initialModel) }
    var showModelPicker by remember { mutableStateOf(false) }

    var activeOperationId by remember { mutableStateOf<String?>(null) }
    val splitState by remember(activeOperationId, splitService) {
        activeOperationId?.let { splitService.observe(it) } ?: flowOf(null)
    }.collectAsStateWithLifecycle(initialValue = null)

    var submitting by remember { mutableStateOf(false) }
    var requestError by remember { mutableStateOf<String?>(null) }

    var localSegments by remember(text) {
        mutableStateOf(
            segments(text).map { range ->
                DistillSplitSegment(start = range.start, end = range.end, target = null, conflicted = false)
            },
        )
    }
    var classifyPreviewTab by remember { mutableStateOf(false) }
    var splittingIndex by remember { mutableStateOf<Int?>(null) }
    var splitCursor by remember { mutableIntStateOf(-1) }

    var rewriteBlocks by remember(text) { mutableStateOf<List<DistillSplitBlock>>(emptyList()) }
    var showOriginalCompare by remember { mutableStateOf(false) }
    var unconfirmedAccepted by remember { mutableStateOf(false) }
    var showRawOutput by remember { mutableStateOf(false) }

    LaunchedEffect(splitState?.operationId, splitState?.status) {
        val current = splitState ?: return@LaunchedEffect
        if (!current.status.isActive) {
            if (current.mode == DistillSplitMode.CLASSIFY && current.segments.isNotEmpty()) {
                localSegments = current.segments
                splittingIndex = null
            } else if (current.mode == DistillSplitMode.REWRITE) {
                rewriteBlocks = current.blocks
            }
            unconfirmedAccepted = false
        }
    }

    val modelResolution = remember(settings, modelOverride, config.defaultModel) {
        DistillGeneration.resolveTarget(
            settings = settings,
            requestSelection = modelOverride,
            configDefaultSelection = config.defaultModel,
        )
    }
    val modelReady = modelResolution is DistillModelResolution.Ready
    val isRunning = submitting || splitState?.status?.isActive == true

    val assembledBlocks = remember(text, localSegments) {
        assemble(text, localSegments)
    }
    val assignedCount = remember(localSegments, resolvedTargets.size) {
        localSegments.count { it.target != null && it.target in resolvedTargets.indices }
    }
    val unassignedCount = localSegments.size - assignedCount
    val conflictCount = remember(localSegments) { localSegments.count { it.conflicted } }

    val stateForMode = splitState?.takeIf { it.mode == mode }
    val isTruncated = stateForMode?.status == DistillSplitStatus.UNCONFIRMED &&
        stateForMode.errorCode == DistillErrorCodes.OUTPUT_TRUNCATED
    val isUnconfirmed = stateForMode?.status == DistillSplitStatus.UNCONFIRMED
    val hasAdoptable = if (mode == DistillSplitMode.CLASSIFY) {
        assembledBlocks.any { it.text.isNotEmpty() }
    } else {
        rewriteBlocks.any { it.text.isNotBlank() }
    }
    val canAdopt = !isRunning && hasAdoptable && (!isUnconfirmed || unconfirmedAccepted)

    fun startSplit() {
        if (isRunning || text.isBlank() || resolvedTargets.isEmpty()) return
        if (!modelReady) {
            showModelPicker = true
            val code = (modelResolution as? DistillModelResolution.Unavailable)?.errorCode
            requestError = context.getString(distillSplitErrorLabelRes(code))
            return
        }
        val nextOpId = Uuid.random().toString()
        submitting = true
        requestError = null
        unconfirmedAccepted = false
        showRawOutput = false
        splittingIndex = null
        scope.launch {
            try {
                val started = splitService.start(
                    DistillSplitRequest(
                        operationId = nextOpId,
                        mode = mode,
                        text = text,
                        targets = resolvedTargets,
                        model = modelOverride,
                    ),
                )
                activeOperationId = started.operationId
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: DistillSplitFailure) {
                if (failure.code in setOf(
                        DistillErrorCodes.NO_MODEL,
                        DistillErrorCodes.MODEL_UNAVAILABLE,
                        DistillErrorCodes.PROVIDER_DISABLED,
                        DistillErrorCodes.SIWC_PHONE_CHAT_ONLY,
                        DistillErrorCodes.CLI_ENV_UNBOUND,
                    )
                ) {
                    showModelPicker = true
                }
                requestError = context.getString(distillSplitErrorLabelRes(failure.code))
            } catch (_: Exception) {
                requestError = context.getString(R.string.distill_job_error_generic)
            } finally {
                submitting = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = rememberGuardedSheetDismiss(sheetState, locked = isRunning, onDismiss = onDismiss),
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.9f)
                    .navigationBarsPadding()
                    .imePadding()
                    .testTag("distill_text_split_sheet"),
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
                        text = stringResource(R.string.distill_split_title),
                        style = MaterialTheme.typography.compactSheetTitle,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = { if (!isRunning) onDismiss() },
                        enabled = !isRunning,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(HugeIcons.Cancel01, stringResource(R.string.cancel), modifier = Modifier.size(18.dp))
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
                    // Mode selection + model summary button
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CliChoiceChip(
                            label = stringResource(R.string.distill_split_mode_classify),
                            selected = mode == DistillSplitMode.CLASSIFY,
                            onClick = {
                                if (!isRunning) {
                                    mode = DistillSplitMode.CLASSIFY
                                    unconfirmedAccepted = false
                                }
                            },
                        )
                        CliChoiceChip(
                            label = stringResource(R.string.distill_split_mode_rewrite),
                            selected = mode == DistillSplitMode.REWRITE,
                            onClick = {
                                if (!isRunning) {
                                    mode = DistillSplitMode.REWRITE
                                    unconfirmedAccepted = false
                                }
                            },
                        )
                        Box(modifier = Modifier.weight(1f))
                        val modelChipText = when (val res = modelResolution) {
                            is DistillModelResolution.Ready ->
                                res.target.selectionSnapshot.modelName?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.distill_split_model_change)
                            is DistillModelResolution.Unavailable ->
                                stringResource(R.string.distill_split_model_change)
                        }
                        TextButton(
                            onClick = { showModelPicker = !showModelPicker },
                            enabled = !isRunning,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = modelChipText,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Icon(
                                if (showModelPicker) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }

                    Text(
                        text = stringResource(
                            if (mode == DistillSplitMode.CLASSIFY) R.string.distill_split_mode_classify_hint
                            else R.string.distill_split_mode_rewrite_hint,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    // Inline model picker when no model is available or user toggled it
                    if (!modelReady || showModelPicker) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (!modelReady) {
                                    Text(
                                        text = stringResource(R.string.distill_split_model_missing),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                                SourceModelPickerContent(
                                    settings = settings,
                                    selection = modelOverride,
                                    configDefault = config.defaultModel,
                                    isSettingsDefaultMode = false,
                                    onSelectionChange = { next ->
                                        requestError = null
                                        modelOverride = next
                                    },
                                    onOpenProviders = { navController.navigate(Screen.SettingProvider) },
                                    inlineInSheet = true,
                                )
                            }
                        }
                    }

                    // Action row: Start / Stop
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (isRunning) {
                            OutlinedButton(
                                onClick = { activeOperationId?.let { splitService.stop(it) } },
                            ) {
                                Icon(HugeIcons.Stop, null, modifier = Modifier.size(15.dp))
                                Text(
                                    text = stringResource(R.string.distill_split_stop),
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text(
                                text = stringResource(R.string.distill_split_running),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Button(
                                onClick = ::startSplit,
                                enabled = text.isNotBlank() && resolvedTargets.isNotEmpty(),
                            ) {
                                Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(15.dp))
                                Text(
                                    text = stringResource(
                                        if (stateForMode != null) R.string.distill_split_restart
                                        else R.string.distill_split_start,
                                    ),
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                        }
                    }

                    requestError?.let { err ->
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    HugeIcons.Alert02,
                                    null,
                                    modifier = Modifier.size(15.dp),
                                    tint = MaterialTheme.colorScheme.error,
                                )
                                Text(
                                    text = err,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }

                    // Status banner for terminal runs
                    if (stateForMode != null && !stateForMode.status.isActive) {
                        val isErrorBanner = stateForMode.status == DistillSplitStatus.FAILED
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = when {
                                isErrorBanner -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
                                stateForMode.status == DistillSplitStatus.COMPLETED -> MaterialTheme.colorScheme.surfaceContainerLow
                                else -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                val statusText = when (stateForMode.status) {
                                    DistillSplitStatus.COMPLETED ->
                                        stringResource(R.string.distill_split_status_completed)
                                    DistillSplitStatus.STOPPED ->
                                        stringResource(R.string.distill_split_status_stopped)
                                    DistillSplitStatus.FAILED ->
                                        stringResource(R.string.distill_split_status_failed) + " " +
                                            stringResource(distillSplitErrorLabelRes(stateForMode.errorCode))
                                    DistillSplitStatus.UNCONFIRMED ->
                                        stringResource(
                                            if (isTruncated) R.string.distill_split_status_truncated
                                            else R.string.distill_split_status_unconfirmed,
                                        )
                                    DistillSplitStatus.RUNNING -> ""
                                }
                                Text(
                                    text = statusText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (isErrorBanner) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurface,
                                )
                                if (isUnconfirmed && hasAdoptable) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { unconfirmedAccepted = !unconfirmedAccepted },
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Checkbox(
                                            checked = unconfirmedAccepted,
                                            onCheckedChange = { unconfirmedAccepted = it },
                                        )
                                        Text(
                                            text = stringResource(R.string.distill_split_confirm_unconfirmed),
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    }
                                }
                                if (stateForMode.rawText.isNotBlank()) {
                                    TextButton(
                                        onClick = { showRawOutput = !showRawOutput },
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.distill_split_raw_output),
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    }
                                    if (showRawOutput) {
                                        Surface(
                                            shape = MaterialTheme.shapes.extraSmall,
                                            color = MaterialTheme.colorScheme.surface,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Text(
                                                text = stateForMode.rawText,
                                                style = MaterialTheme.typography.bodySmall,
                                                modifier = Modifier.padding(8.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Mode body
                    if (mode == DistillSplitMode.CLASSIFY) {
                        val summaryLine = stringResource(
                            R.string.distill_split_summary,
                            localSegments.size,
                            assignedCount,
                            unassignedCount,
                        ) + if (conflictCount > 0) {
                            stringResource(R.string.distill_split_summary_conflict, conflictCount)
                        } else {
                            ""
                        }
                        Text(
                            text = summaryLine,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            CliChoiceChip(
                                label = stringResource(R.string.distill_split_tab_segments),
                                selected = !classifyPreviewTab,
                                onClick = { classifyPreviewTab = false },
                            )
                            CliChoiceChip(
                                label = stringResource(R.string.distill_split_tab_preview),
                                selected = classifyPreviewTab,
                                onClick = { classifyPreviewTab = true },
                            )
                        }

                        if (!classifyPreviewTab) {
                            localSegments.forEachIndexed { index, seg ->
                                val slice = text.substring(seg.start, seg.end)
                                val mid = (seg.start + seg.end) / 2
                                val canSplit = snapSplitOffset(text, seg.start, seg.end, mid) >= 0
                                val canMergeNext = index + 1 < localSegments.size &&
                                    seg.end == localSegments[index + 1].start
                                var menuOpen by remember(index, seg.start, seg.end) { mutableStateOf(false) }

                                Surface(
                                    shape = MaterialTheme.shapes.small,
                                    color = if (seg.target == null) {
                                        MaterialTheme.colorScheme.surfaceContainerLow
                                    } else {
                                        MaterialTheme.colorScheme.surface
                                    },
                                    border = BorderStroke(
                                        width = if (seg.conflicted) 1.dp else 0.5.dp,
                                        color = if (seg.conflicted) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.outlineVariant,
                                    ),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.distill_split_segment_index, index + 1),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.align(Alignment.CenterVertically),
                                            )
                                            if (seg.conflicted) {
                                                Surface(
                                                    shape = MaterialTheme.shapes.extraSmall,
                                                    color = MaterialTheme.colorScheme.errorContainer,
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.distill_split_conflict_badge),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                                    )
                                                }
                                            }
                                            Box {
                                                val currentLabel = seg.target
                                                    ?.takeIf { it in resolvedTargets.indices }
                                                    ?.let { resolvedTargets[it].title }
                                                    ?: stringResource(R.string.distill_split_unassigned)
                                                OutlinedButton(
                                                    onClick = { menuOpen = true },
                                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                                ) {
                                                    Text(
                                                        text = "$currentLabel ▾",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                                DropdownMenu(
                                                    expanded = menuOpen,
                                                    onDismissRequest = { menuOpen = false },
                                                ) {
                                                    DropdownMenuItem(
                                                        text = { Text(stringResource(R.string.distill_split_unassigned)) },
                                                        onClick = {
                                                            menuOpen = false
                                                            localSegments = localSegments.mapIndexed { i, item ->
                                                                if (i == index) item.copy(target = null, conflicted = false)
                                                                else item
                                                            }
                                                        },
                                                    )
                                                    resolvedTargets.forEachIndexed { tIdx, target ->
                                                        DropdownMenuItem(
                                                            text = { Text(target.title) },
                                                            onClick = {
                                                                menuOpen = false
                                                                localSegments = localSegments.mapIndexed { i, item ->
                                                                    if (i == index) item.copy(target = tIdx, conflicted = false)
                                                                    else item
                                                                }
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                            if (canSplit) {
                                                TextButton(
                                                    onClick = {
                                                        if (splittingIndex == index) {
                                                            splittingIndex = null
                                                        } else {
                                                            splittingIndex = index
                                                            splitCursor = snapSplitOffset(text, seg.start, seg.end, mid)
                                                        }
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.distill_split_split_action),
                                                        style = MaterialTheme.typography.labelSmall,
                                                    )
                                                }
                                            }
                                            if (canMergeNext) {
                                                TextButton(
                                                    onClick = {
                                                        localSegments = mergeAdjacentSegments(localSegments, index)
                                                        splittingIndex = null
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                                ) {
                                                    Text(
                                                        text = stringResource(R.string.distill_split_merge_next),
                                                        style = MaterialTheme.typography.labelSmall,
                                                    )
                                                }
                                            }
                                        }

                                        Text(
                                            text = slice,
                                            style = MaterialTheme.typography.bodySmall,
                                        )

                                        if (splittingIndex == index) {
                                            Surface(
                                                shape = MaterialTheme.shapes.extraSmall,
                                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Column(
                                                    modifier = Modifier.padding(8.dp),
                                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                                ) {
                                                    if (splitCursor < 0) {
                                                        Text(
                                                            text = stringResource(R.string.distill_split_split_unavailable),
                                                            style = MaterialTheme.typography.bodySmall,
                                                        )
                                                    } else {
                                                        Text(
                                                            text = stringResource(
                                                                R.string.distill_split_split_pos,
                                                                splitCursor - seg.start,
                                                                seg.end - seg.start,
                                                            ),
                                                            style = MaterialTheme.typography.labelSmall,
                                                        )
                                                        val rangeStart = (seg.start + 1).toFloat()
                                                        val rangeEnd = (seg.end - 1).coerceAtLeast(seg.start + 1).toFloat()
                                                        if (rangeEnd > rangeStart) {
                                                            Slider(
                                                                value = splitCursor.toFloat().coerceIn(rangeStart, rangeEnd),
                                                                onValueChange = { raw ->
                                                                    val snapped = snapSplitOffset(
                                                                        text,
                                                                        seg.start,
                                                                        seg.end,
                                                                        raw.roundToInt(),
                                                                    )
                                                                    if (snapped >= 0) splitCursor = snapped
                                                                },
                                                                valueRange = rangeStart..rangeEnd,
                                                                modifier = Modifier.fillMaxWidth(),
                                                            )
                                                        }
                                                        Text(
                                                            text = stringResource(R.string.distill_split_split_first) + "：",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        )
                                                        Text(
                                                            text = text.substring(seg.start, splitCursor),
                                                            style = MaterialTheme.typography.bodySmall,
                                                            maxLines = 4,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                        Text(
                                                            text = stringResource(R.string.distill_split_split_second) + "：",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        )
                                                        Text(
                                                            text = text.substring(splitCursor, seg.end),
                                                            style = MaterialTheme.typography.bodySmall,
                                                            maxLines = 4,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                        Row(
                                                            modifier = Modifier.fillMaxWidth(),
                                                            horizontalArrangement = Arrangement.End,
                                                        ) {
                                                            TextButton(onClick = { splittingIndex = null }) {
                                                                Text(stringResource(R.string.cancel))
                                                            }
                                                            Button(
                                                                onClick = {
                                                                    localSegments = splitSegmentAt(
                                                                        text,
                                                                        localSegments,
                                                                        index,
                                                                        splitCursor,
                                                                    )
                                                                    splittingIndex = null
                                                                },
                                                            ) {
                                                                Text(stringResource(R.string.distill_split_split_confirm))
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            assembledBlocks.forEach { block ->
                                val title = block.target
                                    ?.takeIf { it in resolvedTargets.indices }
                                    ?.let { resolvedTargets[it].title }
                                    ?: stringResource(R.string.distill_split_unassigned)
                                Surface(
                                    shape = MaterialTheme.shapes.small,
                                    color = if (block.target == null) {
                                        MaterialTheme.colorScheme.surfaceContainerLow
                                    } else {
                                        MaterialTheme.colorScheme.surface
                                    },
                                    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = title,
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Medium,
                                        )
                                        Text(
                                            text = block.text,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        // REWRITE mode
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.distill_split_rewritten_heading),
                                style = MaterialTheme.typography.labelLarge,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(
                                    onClick = { showOriginalCompare = !showOriginalCompare },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.distill_split_tab_compare),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                                TextButton(
                                    onClick = { rewriteBlocks = rewriteBlocks + DistillSplitBlock(target = null, text = "") },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    Icon(HugeIcons.Add01, null, modifier = Modifier.size(14.dp))
                                    Text(
                                        text = stringResource(R.string.distill_split_add_block),
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(start = 2.dp),
                                    )
                                }
                            }
                        }

                        if (showOriginalCompare) {
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.distill_split_original_heading),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = text,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }

                        if (rewriteBlocks.isEmpty()) {
                            Text(
                                text = stringResource(R.string.distill_split_empty_result),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            rewriteBlocks.forEachIndexed { index, block ->
                                var menuOpen by remember(index, rewriteBlocks.size) { mutableStateOf(false) }
                                Surface(
                                    shape = MaterialTheme.shapes.small,
                                    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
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
                                            Box {
                                                val currentLabel = block.target
                                                    ?.takeIf { it in resolvedTargets.indices }
                                                    ?.let { resolvedTargets[it].title }
                                                    ?: stringResource(R.string.distill_split_unassigned)
                                                OutlinedButton(
                                                    onClick = { menuOpen = true },
                                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                                ) {
                                                    Text("$currentLabel ▾", style = MaterialTheme.typography.labelSmall)
                                                }
                                                DropdownMenu(
                                                    expanded = menuOpen,
                                                    onDismissRequest = { menuOpen = false },
                                                ) {
                                                    DropdownMenuItem(
                                                        text = { Text(stringResource(R.string.distill_split_unassigned)) },
                                                        onClick = {
                                                            menuOpen = false
                                                            rewriteBlocks = rewriteBlocks.mapIndexed { i, item ->
                                                                if (i == index) item.copy(target = null) else item
                                                            }
                                                        },
                                                    )
                                                    resolvedTargets.forEachIndexed { tIdx, target ->
                                                        DropdownMenuItem(
                                                            text = { Text(target.title) },
                                                            onClick = {
                                                                menuOpen = false
                                                                rewriteBlocks = rewriteBlocks.mapIndexed { i, item ->
                                                                    if (i == index) item.copy(target = tIdx) else item
                                                                }
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                            IconButton(
                                                onClick = {
                                                    rewriteBlocks = rewriteBlocks.filterIndexed { i, _ -> i != index }
                                                },
                                                modifier = Modifier.size(36.dp),
                                            ) {
                                                Icon(
                                                    HugeIcons.Delete01,
                                                    stringResource(R.string.distill_split_remove_block),
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            }
                                        }
                                        OutlinedTextField(
                                            value = block.text,
                                            onValueChange = { next ->
                                                rewriteBlocks = rewriteBlocks.mapIndexed { i, item ->
                                                    if (i == index) item.copy(text = next) else item
                                                }
                                            },
                                            modifier = Modifier.fillMaxWidth(),
                                            minLines = 3,
                                            maxLines = 10,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AppSpacing.sm, vertical = 8.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss, enabled = !isRunning) {
                        Text(stringResource(R.string.cancel))
                    }
                    Button(
                        enabled = canAdopt,
                        onClick = {
                            val blocks = if (mode == DistillSplitMode.CLASSIFY) assembledBlocks else rewriteBlocks
                            val parts = blocks
                                .filter { b -> if (mode == DistillSplitMode.CLASSIFY) b.text.isNotEmpty() else b.text.isNotBlank() }
                                .map { b ->
                                    val target = b.target?.takeIf { it in resolvedTargets.indices }?.let { resolvedTargets[it] }
                                    DistillFurnaceInputPart(
                                        title = target?.title.orEmpty(),
                                        key = target?.key,
                                        text = b.text,
                                    )
                                }
                            if (parts.isNotEmpty()) onDone(parts)
                        },
                    ) {
                        Text(
                            stringResource(
                                if (mode == DistillSplitMode.CLASSIFY) R.string.distill_split_adopt
                                else R.string.distill_split_adopt_rewrite,
                            ),
                        )
                    }
                }
            }
        }
    }
}

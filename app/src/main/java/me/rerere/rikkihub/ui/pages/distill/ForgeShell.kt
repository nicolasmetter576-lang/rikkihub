package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.Fire
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Stop
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.DistillTrialInput
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgeStep
import me.rerere.rikkihub.data.distill.ForgeSummary
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing

private val FORGE_WIDE_BREAKPOINT = 660.dp

private val FORGE_INCOMING_METHODS = listOf(
    "blend",
    "condense",
    "generalize",
    "branch",
    "feedback",
    "compare",
    "temper",
)

@Composable
internal fun ForgeShellTopBar(
    controller: ForgeShellController,
    styleCount: Int,
    furnaceItemCount: Int,
    gridExpanded: Boolean,
    showGridToggle: Boolean,
    onToggleGrid: () -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenFreeBlend: () -> Unit,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val buffer = state.activeBuffer
    var menuExpanded by remember { mutableStateOf(false) }

    AppTopBar(
        navigationIcon = { BackButton(onClick = onBack) },
        title = {
            Text(
                text = if (showGridToggle && !gridExpanded) forgeMethodName(state.method)
                    else stringResource(R.string.forge_shell_title),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        actions = {
            if (showGridToggle) {
                IconButton(
                    onClick = onToggleGrid,
                    modifier = Modifier.testTag("forge_shell_toggle_grid"),
                ) {
                    Icon(
                        imageVector = if (gridExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = stringResource(
                            if (gridExpanded) R.string.forge_shell_grid_hide else R.string.forge_shell_grid_show,
                        ),
                        modifier = Modifier.size(19.dp),
                    )
                }
            }

            TextButton(
                onClick = onOpenLibrary,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                modifier = Modifier.testTag("forge_shell_open_library"),
            ) {
                Icon(HugeIcons.BookOpen01, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                val libLabel = if (styleCount > 0) {
                    "${stringResource(R.string.forge_shell_open_library)} $styleCount"
                } else {
                    stringResource(R.string.forge_shell_open_library)
                }
                Text(
                    text = libLabel,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                )
            }

            IconButton(
                onClick = { controller.setHistorySheetOpen(true) },
                modifier = Modifier.testTag("forge_shell_history_btn"),
            ) {
                Icon(
                    HugeIcons.TransactionHistory,
                    stringResource(R.string.forge_shell_history),
                    modifier = Modifier.size(19.dp),
                )
            }

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.testTag("forge_shell_more_btn"),
                ) {
                    Icon(HugeIcons.MoreVertical, stringResource(R.string.more_options), modifier = Modifier.size(19.dp))
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.forge_shell_new_session)) },
                        leadingIcon = { Icon(HugeIcons.Add01, null, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            controller.startNewSession()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.forge_shell_models)) },
                        leadingIcon = { Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            controller.setModelsSheetOpen(true)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.forge_shell_preview)) },
                        leadingIcon = { Icon(HugeIcons.Eye, null, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            controller.openPreviewForCurrentMethod()
                        },
                    )
                    if (buffer.mergedSteps.isNotEmpty()) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.forge_shell_rounds)) },
                            leadingIcon = { Icon(HugeIcons.TransactionHistory, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                menuExpanded = false
                                controller.setStepsSheetOpen(true)
                            },
                        )
                    }
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = {
                            val label = if (furnaceItemCount > 0) {
                                stringResource(R.string.forge_shell_free_blend_count, furnaceItemCount)
                            } else {
                                stringResource(R.string.forge_shell_free_blend)
                            }
                            Text(label)
                        },
                        leadingIcon = { Icon(HugeIcons.Fire, null, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            onOpenFreeBlend()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.distill_settings_title)) },
                        leadingIcon = { Icon(HugeIcons.Settings02, null, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            onOpenSettings()
                        },
                    )
                }
            }
        },
    )
}

@Composable
internal fun ForgeShellBody(
    controller: ForgeShellController,
    route: DistillRouteView.Forge,
    styles: List<DistillStyleSummary>,
    settings: Settings,
    configDefaultModel: DistillModelSelection?,
    furnaceItemCount: Int,
    pendingIncoming: ForgeIncomingMaterial?,
    gridExpanded: Boolean,
    onGridExpandedChange: (Boolean) -> Unit,
    onWideLayoutChanged: (Boolean) -> Unit,
    onConsumeIncoming: (Long) -> Unit,
    onCopyText: (String) -> Unit,
    onExtract: () -> Unit,
    onFreeBlend: () -> Unit,
    onTrial: (String) -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenProviders: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val buffer = state.activeBuffer
    val workScrollState = rememberScrollState()
    val sideScrollState = rememberScrollState()
    val scope = rememberCoroutineScope()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        controller.onResume()
    }

    LaunchedEffect(route.method, route.sessionId) {
        controller.syncRoute(route.method, route.sessionId)
    }

    LaunchedEffect(pendingIncoming?.nonce) {
        if (pendingIncoming != null) {
            controller.acceptIncomingMaterial(pendingIncoming)
            onConsumeIncoming(pendingIncoming.nonce)
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val wide = maxWidth >= FORGE_WIDE_BREAKPOINT
        LaunchedEffect(wide) { onWideLayoutChanged(wide) }

        if (wide) {
            Row(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .widthIn(min = 264.dp, max = 320.dp)
                        .fillMaxHeight()
                        .verticalScroll(sideScrollState)
                        .padding(AppSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    DistillForgeGrid(
                        selected = state.method,
                        onSelect = { controller.selectMethod(it) },
                        wide = true,
                    )
                    ForgeSideQuickActions(
                        styleCount = styles.size,
                        furnaceItemCount = furnaceItemCount,
                        onOpenLibrary = onOpenLibrary,
                        onOpenHistory = { controller.setHistorySheetOpen(true) },
                        onOpenFreeBlend = onFreeBlend,
                    )
                }
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .verticalScroll(workScrollState)
                        .padding(horizontal = AppSpacing.md, vertical = AppSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ForgeWorkspaceColumn(
                        controller = controller,
                        state = state,
                        buffer = buffer,
                        styles = styles,
                        onExtract = onExtract,
                        onFreeBlend = onFreeBlend,
                        onTrial = onTrial,
                    )
                    Spacer(Modifier.height(20.dp))
                }
            }
        } else {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(workScrollState)
                        .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AnimatedVisibility(visible = gridExpanded) {
                        DistillForgeGrid(
                            selected = state.method,
                            onSelect = { controller.selectMethod(it) },
                            wide = false,
                        )
                    }
                    ForgeWorkspaceColumn(
                        controller = controller,
                        state = state,
                        buffer = buffer,
                        styles = styles,
                        onExtract = onExtract,
                        onFreeBlend = onFreeBlend,
                        onTrial = onTrial,
                    )
                    Spacer(Modifier.height(56.dp))
                }

                // Quick jump back to the 9-method grid after scrolling down or collapsing it.
                val showJumpToGrid = !gridExpanded || workScrollState.value > 180
                if (showJumpToGrid) {
                    Surface(
                        onClick = {
                            onGridExpandedChange(true)
                            scope.launch { workScrollState.animateScrollTo(0) }
                        },
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        shadowElevation = 3.dp,
                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(AppSpacing.sm)
                            .testTag("forge_shell_jump_grid"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(HugeIcons.ArrowUp01, null, modifier = Modifier.size(14.dp))
                            Text(
                                text = stringResource(R.string.forge_shell_back_to_grid),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }

    // ---- Shell Modals & Dialogs ----

    if (state.modelsSheetOpen) {
        ForgeModelsDialog(
            method = state.method,
            draft = buffer.localDraft,
            settings = settings,
            configDefaultModel = configDefaultModel,
            onDraftChange = controller::onDraftChange,
            onOpenProviders = onOpenProviders,
            onDismiss = { controller.setModelsSheetOpen(false) },
        )
    }

    state.previewDialog?.let { previewState ->
        ForgePreviewDialog(
            state = previewState,
            onConfirmRun = controller::confirmPreviewAndRun,
            onDismiss = controller::dismissPreviewDialog,
        )
    }

    if (state.stepsSheetOpen) {
        ForgeStepsInspectorDialog(
            buffer = buffer,
            busy = state.commandBusy || buffer.hasActiveRun,
            onSelectStep = controller::selectStep,
            onLoadMoreText = controller::loadMoreStepText,
            onCopyText = onCopyText,
            onRetryRun = { runId, stepIds, nonStream ->
                controller.requestRetry(runId = runId, stepIds = stepIds, nonStream = nonStream)
            },
            onDismiss = { controller.setStepsSheetOpen(false) },
        )
    }

    state.retryConfirm?.let { confirmState ->
        ForgeUnconfirmedRetryDialog(
            state = confirmState,
            onConfirm = controller::confirmUnconfirmedRetry,
            onDismiss = controller::dismissRetryConfirm,
        )
    }

    buffer.conflict?.takeIf { it.dialogOpen }?.let { conflict ->
        ForgeDraftConflictDialog(
            conflict = conflict.copy(localDraft = buffer.localDraft),
            onKeepMine = controller::resolveConflictKeepMine,
            onUseRemote = controller::resolveConflictUseRemote,
            onSaveAsNew = controller::resolveConflictSaveAsNew,
            onContinueEditing = controller::dismissConflictDialog,
        )
    }

    if (state.historySheetOpen) {
        ForgeHistoryDialog(
            currentMethod = state.method,
            activeSessionId = buffer.sessionId,
            summaries = state.summaries,
            trashSummaries = state.trashSummaries,
            loadingTrash = state.loadingTrash,
            onSelectSession = controller::openSession,
            onNewSession = { controller.startNewSession(state.method) },
            onDiscardSession = controller::discardSession,
            onRestoreSession = controller::restoreSession,
            onDismiss = { controller.setHistorySheetOpen(false) },
        )
    }

    state.incomingPlacement?.let { incoming ->
        val targetBuf = state.buffers[incoming.targetMethod]
        val hasExisting = targetBuf != null && targetBuf.hasContent
        ForgeIncomingMaterialDialog(
            state = incoming,
            targetHasExisting = hasExisting,
            onTargetMethodChange = controller::setIncomingTargetMethod,
            onStartNew = { controller.applyIncomingAsNew(incoming.material, incoming.targetMethod) },
            onAppendCurrent = { controller.applyIncomingToCurrent(incoming.material, incoming.targetMethod, asPrimary = false) },
            onReplacePrimary = { controller.applyIncomingToCurrent(incoming.material, incoming.targetMethod, asPrimary = true) },
            onDismiss = controller::dismissIncomingPlacement,
        )
    }

    state.transferPlacement?.let { transfer ->
        val blendName = forgeMethodName("blend")
        val targetLabel = transfer.targetBlend.title.ifBlank {
            stringResource(R.string.forge_shell_untitled_session, blendName)
        }
        AlertDialog(
            onDismissRequest = controller::dismissTransferPlacement,
            title = { Text(stringResource(R.string.forge_shell_incoming_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = stringResource(
                            R.string.forge_shell_incoming_existing_note,
                            blendName,
                            targetLabel,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        onClick = { controller.confirmTransferPlacement(appendToExisting = false) },
                        modifier = Modifier.fillMaxWidth().testTag("forge_transfer_new_btn"),
                    ) {
                        Text(stringResource(R.string.forge_shell_incoming_new_session))
                    }
                    OutlinedButton(
                        onClick = { controller.confirmTransferPlacement(appendToExisting = true) },
                        modifier = Modifier.fillMaxWidth().testTag("forge_transfer_append_btn"),
                    ) {
                        Text(stringResource(R.string.forge_shell_incoming_append))
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = controller::dismissTransferPlacement) {
                    Text(stringResource(R.string.forge_shell_cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeSideQuickActions(
    styleCount: Int,
    furnaceItemCount: Int,
    onOpenLibrary: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenFreeBlend: () -> Unit,
) {
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(
                onClick = onOpenLibrary,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Icon(HugeIcons.BookOpen01, null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                val label = if (styleCount > 0) {
                    "${stringResource(R.string.forge_shell_open_library)} $styleCount"
                } else {
                    stringResource(R.string.forge_shell_open_library)
                }
                Text(label, style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(
                onClick = onOpenHistory,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Icon(HugeIcons.TransactionHistory, null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.forge_shell_history), style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(
                onClick = onOpenFreeBlend,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Icon(HugeIcons.Fire, null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    text = if (furnaceItemCount > 0) {
                        stringResource(R.string.forge_shell_free_blend_count, furnaceItemCount)
                    } else {
                        stringResource(R.string.forge_shell_free_blend)
                    },
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeWorkspaceColumn(
    controller: ForgeShellController,
    state: ForgeShellUiState,
    buffer: ForgeMethodBuffer,
    styles: List<DistillStyleSummary>,
    onExtract: () -> Unit,
    onFreeBlend: () -> Unit,
    onTrial: (String) -> Unit,
) {
    val busy = state.commandBusy || buffer.hasActiveRun
    val methodName = forgeMethodName(state.method)
    val steps = buffer.mergedSteps
    val hasCustomModel = buffer.localDraft.model != null ||
        buffer.localDraft.writer != null ||
        buffer.localDraft.reviewer != null
    val showSessionHeader = buffer.hasContent ||
        steps.isNotEmpty() ||
        buffer.dirty ||
        buffer.saving ||
        buffer.summary != null ||
        hasCustomModel

    // Session header strip: omitted on a clean blank draft so primary inputs fit on the first screen.
    if (showSessionHeader) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val sessionTitle = buffer.localDraft.title.ifBlank {
                            buffer.summary?.title?.ifBlank { null }
                                ?: stringResource(R.string.forge_shell_untitled_session, methodName)
                        }
                        Text(
                            text = sessionTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )

                        val statusText = when {
                            buffer.saving -> stringResource(R.string.forge_shell_draft_saving)
                            buffer.dirty -> stringResource(R.string.forge_shell_draft_dirty)
                            buffer.summary != null -> stringResource(R.string.forge_shell_draft_saved, buffer.summary.revision)
                            else -> stringResource(R.string.forge_shell_unsaved_new)
                        }
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = if (buffer.dirty) {
                                MaterialTheme.colorScheme.tertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                            modifier = Modifier.clickable(enabled = buffer.dirty && !buffer.saving) {
                                controller.saveNow()
                            },
                        ) {
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (buffer.dirty) {
                                    MaterialTheme.colorScheme.onTertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val modelChipLabel = buffer.localDraft.model?.modelName?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.forge_shell_models)
                        CliChoiceChip(
                            label = modelChipLabel,
                            selected = hasCustomModel,
                            onClick = { controller.setModelsSheetOpen(true) },
                            modifier = Modifier.testTag("forge_shell_models_chip"),
                        )
                        CliChoiceChip(
                            label = stringResource(R.string.forge_shell_preview),
                            selected = false,
                            onClick = { controller.openPreviewForCurrentMethod() },
                            modifier = Modifier.testTag("forge_shell_preview_chip"),
                        )
                        if (steps.isNotEmpty()) {
                            CliChoiceChip(
                                label = stringResource(R.string.forge_shell_rounds_count, steps.size),
                                selected = state.stepsSheetOpen,
                                onClick = { controller.setStepsSheetOpen(true) },
                                modifier = Modifier.testTag("forge_shell_rounds_chip"),
                            )
                        }
                        if (buffer.hasContent) {
                            CliChoiceChip(
                                label = stringResource(R.string.forge_shell_new_session),
                                selected = false,
                                onClick = { controller.startNewSession(state.method) },
                                modifier = Modifier.testTag("forge_shell_new_session_chip"),
                            )
                        }
                    }
                }
            }
        }
    }

    // Restore generation changed notice (local draft stays preserved).
    if (buffer.generationStale) {
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
            modifier = Modifier.fillMaxWidth().testTag("forge_shell_generation_banner"),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.forge_shell_generation_banner),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = controller::reloadAfterGenerationChange,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(stringResource(R.string.forge_shell_generation_reload), style = MaterialTheme.typography.labelMedium)
                    }
                    if (buffer.dirty || buffer.localDraft.hasSubstantiveInput(state.method)) {
                        OutlinedButton(
                            onClick = controller::resolveConflictSaveAsNew,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(stringResource(R.string.forge_shell_conflict_save_new), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }

    // Draft version conflict notice (local draft stays preserved).
    if (buffer.conflict != null) {
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
            modifier = Modifier.fillMaxWidth().testTag("forge_shell_conflict_banner"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(HugeIcons.Alert02, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
                Text(
                    text = stringResource(R.string.forge_shell_conflict_banner),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = controller::openConflictDialog,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(stringResource(R.string.forge_shell_conflict_review))
                }
            }
        }
    }

    // Translated error banner.
    buffer.errorMessage?.let { err ->
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
            modifier = Modifier.fillMaxWidth().testTag("forge_shell_error_banner"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(HugeIcons.Alert02, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = controller::dismissError,
                    modifier = Modifier.size(24.dp),
                ) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.forge_shell_close), modifier = Modifier.size(14.dp))
                }
            }
        }
    }

    // Run progress, honest multi-status summary, stop & targeted retry bar.
    if (buffer.hasActiveRun || steps.isNotEmpty()) {
        ForgeRunStatusBar(
            buffer = buffer,
            steps = steps,
            busy = busy,
            onStop = controller::stopActiveRun,
            onInspect = { controller.setStepsSheetOpen(true) },
            onRetryFailed = { runId, ids ->
                controller.requestRetry(runId = runId, stepIds = ids, nonStream = false)
            },
            onRetryUnconfirmed = { runId, ids ->
                controller.requestRetry(runId = runId, stepIds = ids, nonStream = false)
            },
        )
    }

    if (buffer.loadingSession && steps.isEmpty() && buffer.summary == null) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp))
        }
    } else {
        ForgeWorkbench(
            method = state.method,
            draft = buffer.localDraft,
            onChange = controller::onDraftChange,
            styles = styles,
            steps = steps,
            busy = busy,
            onCommand = { verb, cmd -> controller.executeCommand(verb, cmd) },
            onExtract = onExtract,
            onFreeBlend = onFreeBlend,
            onTrial = onTrial,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeRunStatusBar(
    buffer: ForgeMethodBuffer,
    steps: List<ForgeStep>,
    busy: Boolean,
    onStop: () -> Unit,
    onInspect: () -> Unit,
    onRetryFailed: (runId: String, stepIds: List<String>) -> Unit,
    onRetryUnconfirmed: (runId: String, stepIds: List<String>) -> Unit,
) {
    val latestRunId = buffer.activeRunId ?: steps.lastOrNull()?.runId ?: return
    val runSteps = remember(steps, latestRunId) { steps.filter { it.runId == latestRunId } }
    if (runSteps.isEmpty() && !buffer.hasActiveRun) return

    val latestUnitSteps = remember(runSteps) {
        runSteps.groupBy { it.unitKey }.values.map { list -> list.maxBy { it.attempt } }
    }
    val doneCount = latestUnitSteps.count { it.status == "done" }
    val partialCount = latestUnitSteps.count { it.status == "partial" }
    val unconfirmedSteps = latestUnitSteps.filter { it.status == "unconfirmed" }
    val failedSteps = latestUnitSteps.filter { it.status == "failed" || it.status == "stopped" || it.status == "partial" }
    val stoppedCount = latestUnitSteps.count { it.status == "stopped" }
    val failedOnlyCount = latestUnitSteps.count { it.status == "failed" }

    val needsAttention = buffer.hasActiveRun || unconfirmedSteps.isNotEmpty() || failedSteps.isNotEmpty()
    if (!needsAttention && latestUnitSteps.size <= 1) return

    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (unconfirmedSteps.isNotEmpty() || failedOnlyCount > 0) {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth().testTag("forge_shell_run_status_bar"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (buffer.hasActiveRun) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(
                        text = stringResource(
                            R.string.forge_shell_run_active,
                            doneCount,
                            latestUnitSteps.size.coerceAtLeast(1),
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = onStop,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("forge_shell_stop_btn"),
                    ) {
                        Icon(HugeIcons.Stop, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.forge_shell_run_stop), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (doneCount > 0) {
                    ForgeMiniBadge(
                        text = stringResource(R.string.forge_shell_run_summary_done, doneCount),
                        isError = false,
                    )
                }
                if (partialCount > 0) {
                    ForgeMiniBadge(
                        text = stringResource(R.string.forge_shell_run_summary_partial, partialCount),
                        isError = false,
                    )
                }
                if (unconfirmedSteps.isNotEmpty()) {
                    ForgeMiniBadge(
                        text = stringResource(R.string.forge_shell_run_summary_unconfirmed, unconfirmedSteps.size),
                        isError = true,
                    )
                }
                if (failedOnlyCount > 0) {
                    ForgeMiniBadge(
                        text = stringResource(R.string.forge_shell_run_summary_failed, failedOnlyCount),
                        isError = true,
                    )
                }
                if (stoppedCount > 0) {
                    ForgeMiniBadge(
                        text = stringResource(R.string.forge_shell_run_summary_stopped, stoppedCount),
                        isError = false,
                    )
                }
            }

            if (!buffer.hasActiveRun) {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (failedSteps.isNotEmpty()) {
                            FilledTonalButton(
                                onClick = { onRetryFailed(latestRunId, failedSteps.map { it.id }) },
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.testTag("forge_shell_retry_failed_btn"),
                            ) {
                                Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.forge_shell_retry_failed), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        if (unconfirmedSteps.isNotEmpty()) {
                            OutlinedButton(
                                onClick = { onRetryUnconfirmed(latestRunId, unconfirmedSteps.map { it.id }) },
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.testTag("forge_shell_retry_unconfirmed_btn"),
                            ) {
                                Icon(HugeIcons.Alert02, null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.forge_shell_retry_unconfirmed), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        TextButton(
                            onClick = onInspect,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(stringResource(R.string.forge_shell_rounds), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ForgeMiniBadge(text: String, isError: Boolean) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

// ---- Model Selection Dialog ----

@Composable
private fun ForgeModelsDialog(
    method: String,
    draft: ForgeDraft,
    settings: Settings,
    configDefaultModel: DistillModelSelection?,
    onDraftChange: (ForgeDraft) -> Unit,
    onOpenProviders: () -> Unit,
    onDismiss: () -> Unit,
) {
    val showWriter = method in setOf("heart", "generalize", "branch", "compare", "temper", "feedback", "blend", "condense")
    val showReviewer = method == "temper"

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.forge_shell_models_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.forge_shell_models_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Text(
                    text = stringResource(R.string.forge_shell_model_analysis),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                SourceModelPickerContent(
                    settings = settings,
                    selection = draft.model,
                    configDefault = configDefaultModel,
                    isSettingsDefaultMode = false,
                    onSelectionChange = { next -> onDraftChange(draft.copy(model = next)) },
                    onOpenProviders = onOpenProviders,
                )

                if (showWriter) {
                    HorizontalDivider()
                    Text(
                        text = stringResource(R.string.forge_shell_model_writer),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    SourceModelPickerContent(
                        settings = settings,
                        selection = draft.writer,
                        configDefault = draft.model ?: configDefaultModel,
                        isSettingsDefaultMode = false,
                        onSelectionChange = { next -> onDraftChange(draft.copy(writer = next)) },
                        onOpenProviders = onOpenProviders,
                    )
                }

                if (showReviewer) {
                    HorizontalDivider()
                    Text(
                        text = stringResource(R.string.forge_shell_model_reviewer),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    SourceModelPickerContent(
                        settings = settings,
                        selection = draft.reviewer,
                        configDefault = draft.model ?: configDefaultModel,
                        isSettingsDefaultMode = false,
                        onSelectionChange = { next -> onDraftChange(draft.copy(reviewer = next)) },
                        onOpenProviders = onOpenProviders,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.forge_shell_close))
            }
        },
    )
}

// ---- Pre-Run Preview Dialog ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgePreviewDialog(
    state: ForgePreviewDialogState,
    onConfirmRun: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            val actionLabel = if (state.command.action.isNotBlank()) {
                "${stringResource(R.string.forge_shell_preview_title)} · ${stringResource(forgeStepKindLabelRes(state.command.action))}"
            } else {
                stringResource(R.string.forge_shell_preview_title)
            }
            Text(actionLabel)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when {
                    state.loading -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text(
                                text = stringResource(R.string.forge_shell_preview_loading),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    state.error != null -> {
                        Text(
                            text = state.error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    state.preview != null -> {
                        val preview = state.preview
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ForgeMiniBadge(
                                text = stringResource(R.string.forge_shell_preview_summary, preview.count),
                                isError = false,
                            )
                            if (preview.reusable > 0) {
                                ForgeMiniBadge(
                                    text = stringResource(R.string.forge_shell_preview_reusable, preview.reusable),
                                    isError = false,
                                )
                            }
                        }

                        if (preview.count > preview.requests.size) {
                            Text(
                                text = stringResource(R.string.forge_shell_preview_follow_up),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (preview.models.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.forge_shell_preview_models),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            preview.models.distinct().forEach { model ->
                                val label = listOfNotNull(
                                    model.providerName?.takeIf { it.isNotBlank() },
                                    model.modelName?.takeIf { it.isNotBlank() } ?: model.modelId?.takeIf { it.isNotBlank() },
                                    model.thinkingEffort?.takeIf { it.isNotBlank() },
                                ).joinToString(" · ")
                                if (label.isNotBlank()) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }

                        if (preview.pending.isNotEmpty()) {
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.forge_shell_preview_pending_title),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                    preview.pending.forEach { item ->
                                        Text(
                                            text = "• $item",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onErrorContainer,
                                        )
                                    }
                                }
                            }
                        }

                        if (preview.requests.isEmpty()) {
                            Text(
                                text = stringResource(R.string.forge_shell_preview_empty_inputs),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Text(
                                text = stringResource(R.string.forge_shell_preview_inputs_title, preview.requests.size),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            preview.requests.forEachIndexed { idx, input ->
                                ForgePreviewInputCard(index = idx + 1, input = input)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (state.preview != null && !state.loading) {
                Button(
                    onClick = onConfirmRun,
                    enabled = state.preview.count > 0 || state.preview.reusable > 0,
                    modifier = Modifier.testTag("forge_shell_preview_confirm_run"),
                ) {
                    Text(stringResource(R.string.forge_shell_preview_run_btn))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.forge_shell_close))
            }
        },
    )
}

@Composable
private fun ForgePreviewInputCard(index: Int, input: DistillTrialInput) {
    var expanded by remember(index, input.questionId) { mutableStateOf(index == 1) }
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(
                        R.string.forge_shell_preview_input_item,
                        index,
                        input.questionId.ifBlank { "#$index" },
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            }
            if (expanded) {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (input.system.isNotBlank()) {
                            Text(
                                text = stringResource(R.string.forge_shell_preview_system),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = input.system,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (input.user.isNotBlank()) {
                            Text(
                                text = stringResource(R.string.forge_shell_preview_user),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = input.user,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (input.messages.isNotEmpty() && input.system.isBlank() && input.user.isBlank()) {
                            Text(
                                text = stringResource(R.string.forge_shell_preview_messages, input.messages.size),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            input.messages.forEach { msg ->
                                Text(
                                    text = "[${msg.role}] ${msg.text}",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---- Rounds & Step Inspector Dialog (with Targeted Retry & UTF-16 Pagination) ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeStepsInspectorDialog(
    buffer: ForgeMethodBuffer,
    busy: Boolean,
    onSelectStep: (String?) -> Unit,
    onLoadMoreText: (String) -> Unit,
    onCopyText: (String) -> Unit,
    onRetryRun: (runId: String, stepIds: List<String>, nonStream: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val steps = buffer.mergedSteps
    val currentRev = buffer.summary?.revision ?: 0L
    val groupedRuns = remember(steps) {
        val map = LinkedHashMap<String, MutableList<ForgeStep>>()
        for (step in steps) {
            map.getOrPut(step.runId) { mutableListOf() }.add(step)
        }
        map.entries.toList().reversed()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.forge_shell_rounds)) },
        text = {
            if (steps.isEmpty()) {
                Text(
                    text = stringResource(R.string.forge_shell_steps_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 500.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    groupedRuns.forEachIndexed { runIdx, (runId, runSteps) ->
                        val runOrdinal = groupedRuns.size - runIdx
                        val latestIdByUnit = runSteps
                            .groupBy { it.unitKey }
                            .mapValues { (_, list) -> list.maxBy { it.attempt }.id }
                        val latestUnitSteps = runSteps.filter { latestIdByUnit[it.unitKey] == it.id }
                        val retryableFailed = latestUnitSteps.filter {
                            it.status == "failed" || it.status == "stopped" || it.status == "partial"
                        }
                        val retryableUnconfirmed = latestUnitSteps.filter { it.status == "unconfirmed" }

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.forge_shell_run_group_title,
                                        "#$runOrdinal",
                                        runSteps.size,
                                    ),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                if (!busy && retryableFailed.isNotEmpty()) {
                                    TextButton(
                                        onClick = { onRetryRun(runId, retryableFailed.map { it.id }, false) },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                    ) {
                                        Text(stringResource(R.string.forge_shell_retry_failed), style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                                if (!busy && retryableUnconfirmed.isNotEmpty()) {
                                    TextButton(
                                        onClick = { onRetryRun(runId, retryableUnconfirmed.map { it.id }, false) },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                    ) {
                                        Text(stringResource(R.string.forge_shell_retry_unconfirmed), style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }

                            runSteps.forEach { step ->
                                val expanded = buffer.selectedStepId == step.id
                                val isLoadingMore = step.id in buffer.loadingStepIds
                                Surface(
                                    shape = MaterialTheme.shapes.small,
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = stringResource(forgeStepKindLabelRes(step.kind)),
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.weight(1f),
                                            )
                                            ForgeMiniBadge(
                                                text = stringResource(forgeStepStatusLabelRes(step.status)),
                                                isError = step.status == "failed" || step.status == "unconfirmed",
                                            )
                                        }

                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.forge_shell_step_attempt, step.attempt),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            step.source?.let { src ->
                                                val srcLabel = if (src == 0) {
                                                    stringResource(R.string.forge_shell_step_source_new)
                                                } else {
                                                    stringResource(R.string.forge_shell_step_source_idx, src)
                                                }
                                                Text(
                                                    text = "· $srcLabel",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            step.model?.modelName?.takeIf { it.isNotBlank() }?.let { modelName ->
                                                Text(
                                                    text = "· $modelName",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            if (currentRev > 0 && step.baseRevision in 1 until currentRev) {
                                                Text(
                                                    text = "· ${stringResource(R.string.forge_shell_step_based_on_earlier, step.baseRevision)}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.tertiary,
                                                )
                                            }
                                        }

                                        if (!step.errorCode.isNullOrBlank()) {
                                            Text(
                                                text = translateForgeError(context, step.errorCode),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.error,
                                            )
                                        }

                                        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                TextButton(
                                                    onClick = { onSelectStep(if (expanded) null else step.id) },
                                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                                ) {
                                                    Text(
                                                        text = stringResource(
                                                            if (expanded) R.string.forge_shell_step_hide_detail
                                                            else R.string.forge_shell_step_view_detail,
                                                        ),
                                                        style = MaterialTheme.typography.labelSmall,
                                                    )
                                                }
                                                if (!busy && step.isRetryableStatus() && latestIdByUnit[step.unitKey] == step.id) {
                                                    TextButton(
                                                        onClick = { onRetryRun(runId, listOf(step.id), false) },
                                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                                    ) {
                                                        Text(stringResource(R.string.forge_shell_retry_unit), style = MaterialTheme.typography.labelSmall)
                                                    }
                                                    TextButton(
                                                        onClick = { onRetryRun(runId, listOf(step.id), true) },
                                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                                    ) {
                                                        Text(stringResource(R.string.forge_shell_retry_non_stream), style = MaterialTheme.typography.labelSmall)
                                                    }
                                                }
                                            }
                                        }

                                        if (expanded) {
                                            HorizontalDivider()
                                            val output = step.output
                                            if (output == null) {
                                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                            } else {
                                                val usage = output.usage
                                                if (usage.promptTokens != null || usage.completionTokens != null) {
                                                    Text(
                                                        text = stringResource(
                                                            R.string.forge_shell_step_usage,
                                                            usage.promptTokens ?: 0L,
                                                            usage.completionTokens ?: 0L,
                                                        ),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                }
                                                if (output.warnings.isNotEmpty()) {
                                                    Text(
                                                        text = stringResource(R.string.forge_shell_step_warnings),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.tertiary,
                                                    )
                                                    output.warnings.forEach { w ->
                                                        Text("• $w", style = MaterialTheme.typography.bodySmall)
                                                    }
                                                }
                                                val textToShow = output.text.ifBlank {
                                                    output.style?.rendered.orEmpty()
                                                }
                                                if (textToShow.isNotBlank()) {
                                                    Row(
                                                        modifier = Modifier.fillMaxWidth(),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.SpaceBetween,
                                                    ) {
                                                        Text(
                                                            text = stringResource(R.string.forge_shell_step_raw_output),
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.primary,
                                                        )
                                                        TextButton(
                                                            onClick = { onCopyText(textToShow) },
                                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                                        ) {
                                                            Icon(HugeIcons.Copy01, null, modifier = Modifier.size(13.dp))
                                                            Spacer(Modifier.width(3.dp))
                                                            Text(stringResource(R.string.forge_shell_step_copy), style = MaterialTheme.typography.labelSmall)
                                                        }
                                                    }
                                                    SelectionContainer {
                                                        Text(
                                                            text = textToShow,
                                                            style = MaterialTheme.typography.bodySmall,
                                                        )
                                                    }
                                                }
                                                if (step.total > step.end && step.end > 0) {
                                                    OutlinedButton(
                                                        onClick = { onLoadMoreText(step.id) },
                                                        enabled = !isLoadingMore,
                                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                    ) {
                                                        Text(
                                                            text = stringResource(
                                                                R.string.forge_shell_step_load_more,
                                                                step.end,
                                                                step.total,
                                                            ),
                                                            style = MaterialTheme.typography.labelSmall,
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
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.forge_shell_close))
            }
        },
    )
}

// ---- Unconfirmed Retry Confirmation Dialog ----

@Composable
private fun ForgeUnconfirmedRetryDialog(
    state: ForgeRetryConfirmState,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.forge_shell_unconfirmed_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.forge_shell_unconfirmed_desc, state.unconfirmedSteps.size),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (state.command.nonStream) {
                    Text(
                        text = stringResource(R.string.forge_shell_unconfirmed_non_stream_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                state.unconfirmedSteps.forEach { step ->
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "${stringResource(forgeStepKindLabelRes(step.kind))} · ${stringResource(R.string.forge_shell_step_attempt, step.attempt)}",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = listOfNotNull(
                                    step.unitKey.takeIf { it.isNotBlank() },
                                    step.taskId?.takeIf { it.isNotBlank() },
                                ).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                modifier = Modifier.testTag("forge_shell_unconfirmed_confirm_btn"),
            ) {
                Text(stringResource(R.string.forge_shell_unconfirmed_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.forge_shell_cancel))
            }
        },
    )
}

// ---- Draft Conflict Resolution Dialog ----

@Composable
private fun ForgeDraftConflictDialog(
    conflict: ForgeDraftConflict,
    onKeepMine: () -> Unit,
    onUseRemote: () -> Unit,
    onSaveAsNew: () -> Unit,
    onContinueEditing: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onContinueEditing,
        title = { Text(stringResource(R.string.forge_shell_conflict_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(
                        R.string.forge_shell_conflict_desc,
                        conflict.remoteSession.summary.revision,
                        conflict.baseRevision,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )

                ForgeDraftSnapshotCard(
                    heading = stringResource(R.string.forge_shell_conflict_local),
                    draft = conflict.localDraft,
                )
                ForgeDraftSnapshotCard(
                    heading = stringResource(R.string.forge_shell_conflict_remote),
                    draft = conflict.remoteSession.draft,
                )

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(
                        onClick = onKeepMine,
                        modifier = Modifier.fillMaxWidth().testTag("forge_conflict_keep_mine"),
                    ) {
                        Text(stringResource(R.string.forge_shell_conflict_keep_mine))
                    }
                    OutlinedButton(
                        onClick = onUseRemote,
                        modifier = Modifier.fillMaxWidth().testTag("forge_conflict_use_remote"),
                    ) {
                        Text(stringResource(R.string.forge_shell_conflict_use_remote))
                    }
                    OutlinedButton(
                        onClick = onSaveAsNew,
                        modifier = Modifier.fillMaxWidth().testTag("forge_conflict_save_new"),
                    ) {
                        Text(stringResource(R.string.forge_shell_conflict_save_new))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onContinueEditing) {
                Text(stringResource(R.string.forge_shell_conflict_continue_edit))
            }
        },
    )
}

@Composable
private fun ForgeDraftSnapshotCard(heading: String, draft: ForgeDraft) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        SelectionContainer {
            Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = heading,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = stringResource(
                        R.string.forge_shell_conflict_summary_fields,
                        draft.title.ifBlank { "—" },
                        draft.sources.size,
                        draft.choices.size,
                        draft.marks.size,
                        draft.tasks.size,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val previewText = listOf(draft.intent, draft.direction, draft.keep, draft.feedback)
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
                if (previewText.isNotBlank()) {
                    Text(
                        text = previewText,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

// ---- History & Trash Dialog ----

private enum class ForgeHistoryTab { METHOD, ALL, TRASH }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeHistoryDialog(
    currentMethod: String,
    activeSessionId: String?,
    summaries: List<ForgeSummary>,
    trashSummaries: List<ForgeSummary>,
    loadingTrash: Boolean,
    onSelectSession: (ForgeSummary) -> Unit,
    onNewSession: () -> Unit,
    onDiscardSession: (String) -> Unit,
    onRestoreSession: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var tab by remember { mutableStateOf(ForgeHistoryTab.METHOD) }
    val filtered = remember(tab, currentMethod, summaries, trashSummaries) {
        when (tab) {
            ForgeHistoryTab.METHOD -> summaries.filter { it.method == currentMethod && it.deletedAt == null }
            ForgeHistoryTab.ALL -> summaries.filter { it.deletedAt == null }
            ForgeHistoryTab.TRASH -> trashSummaries
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(stringResource(R.string.forge_shell_history_title))
                TextButton(
                    onClick = onNewSession,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Icon(HugeIcons.Add01, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(3.dp))
                    Text(stringResource(R.string.forge_shell_new_session), style = MaterialTheme.typography.labelMedium)
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CliChoiceChip(
                            label = stringResource(R.string.forge_shell_history_tab_method),
                            selected = tab == ForgeHistoryTab.METHOD,
                            onClick = { tab = ForgeHistoryTab.METHOD },
                        )
                        CliChoiceChip(
                            label = stringResource(R.string.forge_shell_history_tab_all),
                            selected = tab == ForgeHistoryTab.ALL,
                            onClick = { tab = ForgeHistoryTab.ALL },
                        )
                        CliChoiceChip(
                            label = stringResource(R.string.forge_shell_history_tab_trash),
                            selected = tab == ForgeHistoryTab.TRASH,
                            onClick = { tab = ForgeHistoryTab.TRASH },
                        )
                    }
                }

                if (tab == ForgeHistoryTab.TRASH && loadingTrash) {
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    }
                } else if (filtered.isEmpty()) {
                    Text(
                        text = stringResource(
                            if (tab == ForgeHistoryTab.TRASH) R.string.forge_shell_history_trash_empty
                            else R.string.forge_shell_history_empty,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                } else {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        filtered.forEach { item ->
                            val isCurrent = item.id == activeSessionId
                            val methodTitle = forgeMethodName(item.method)
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = if (isCurrent) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLow
                                },
                                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = tab != ForgeHistoryTab.TRASH) {
                                        onSelectSession(item)
                                    },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = item.title.ifBlank {
                                                stringResource(R.string.forge_shell_untitled_session, methodTitle)
                                            },
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(
                                                text = methodTitle,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                            Text(
                                                text = "v${item.revision}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            if (isCurrent) {
                                                Text(
                                                    text = stringResource(R.string.forge_shell_history_current),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                )
                                            }
                                            if (item.activeRunId != null) {
                                                Text(
                                                    text = stringResource(R.string.forge_shell_history_running),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.tertiary,
                                                )
                                            }
                                        }
                                    }

                                    if (tab == ForgeHistoryTab.TRASH) {
                                        TextButton(
                                            onClick = { onRestoreSession(item.id) },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        ) {
                                            Text(stringResource(R.string.forge_shell_history_restore), style = MaterialTheme.typography.labelMedium)
                                        }
                                    } else {
                                        IconButton(
                                            onClick = { onDiscardSession(item.id) },
                                            modifier = Modifier.size(30.dp),
                                        ) {
                                            Icon(
                                                HugeIcons.Delete01,
                                                stringResource(R.string.forge_shell_history_discard),
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.forge_shell_close))
            }
        },
    )
}

// ---- Incoming Material Placement Dialog ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeIncomingMaterialDialog(
    state: ForgeIncomingPlacementState,
    targetHasExisting: Boolean,
    onTargetMethodChange: (String) -> Unit,
    onStartNew: () -> Unit,
    onAppendCurrent: () -> Unit,
    onReplacePrimary: () -> Unit,
    onDismiss: () -> Unit,
) {
    val targetMethodName = forgeMethodName(state.targetMethod)
    val materialLabel = state.material.label.ifBlank { state.material.source.name }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.forge_shell_incoming_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.forge_shell_incoming_method_label),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FORGE_INCOMING_METHODS.forEach { method ->
                            CliChoiceChip(
                                label = forgeMethodName(method),
                                selected = state.targetMethod == method,
                                onClick = { onTargetMethodChange(method) },
                            )
                        }
                    }
                }

                if (targetHasExisting) {
                    Text(
                        text = stringResource(
                            R.string.forge_shell_incoming_existing_note,
                            targetMethodName,
                            materialLabel,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(
                        onClick = onStartNew,
                        modifier = Modifier.fillMaxWidth().testTag("forge_incoming_new_btn"),
                    ) {
                        Text(stringResource(R.string.forge_shell_incoming_new_session))
                    }
                    if (targetHasExisting) {
                        OutlinedButton(
                            onClick = onAppendCurrent,
                            modifier = Modifier.fillMaxWidth().testTag("forge_incoming_append_btn"),
                        ) {
                            Text(stringResource(R.string.forge_shell_incoming_append))
                        }
                        if (state.targetMethod == "blend") {
                            OutlinedButton(
                                onClick = onReplacePrimary,
                                modifier = Modifier.fillMaxWidth().testTag("forge_incoming_primary_btn"),
                            ) {
                                Text(stringResource(R.string.forge_shell_incoming_replace_primary))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.forge_shell_cancel))
            }
        },
    )
}

package me.rerere.rikkihub.ui.pages.distill

import android.content.Context
import android.os.SystemClock
import android.text.format.DateUtils
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.DistillTrialInput
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgePresentation
import me.rerere.rikkihub.data.distill.ForgeSource
import me.rerere.rikkihub.data.distill.ForgeStep
import me.rerere.rikkihub.data.distill.ForgeSummary
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.LocalFinishes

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

private val FORGE_MULTI_SOURCE_METHODS = setOf("blend", "compare")

private val LIVE_HEADING_REGEX = Regex("""(?m)^(?:#{1,3}\s+|【)([^】\r\n]{1,16})】?""")

// ---- Top Bar ----

@Composable
internal fun ForgeShellTopBar(
    controller: ForgeShellController,
    styleCount: Int,
    furnaceItemCount: Int,
    onOpenLibrary: () -> Unit,
    onOpenFreeBlend: () -> Unit,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit,
    onNewExtractDraft: (() -> Unit)? = null,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    AppTopBar(
        navigationIcon = { BackButton(onClick = onBack) },
        title = {
            Text(
                text = stringResource(R.string.forge_shell_title),
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 16.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        actions = {
            val topBarActionInk = if (LocalDesign.current.id == "classic") {
                LocalContentColor.current
            } else {
                MaterialTheme.colorScheme.primary
            }
            TextButton(
                onClick = onOpenLibrary,
                colors = ButtonDefaults.textButtonColors(contentColor = topBarActionInk),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                modifier = Modifier.testTag("forge_shell_open_library"),
            ) {
                val libLabel = if (styleCount > 0) {
                    "${stringResource(R.string.forge_shell_open_library)} $styleCount"
                } else {
                    stringResource(R.string.forge_shell_open_library)
                }
                Text(
                    text = libLabel,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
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

            IconButton(
                onClick = {
                    val buf = state.activeBuffer
                    val seg = buf.record?.segment?.ifBlank { defaultSegmentForMethod(state.method) }
                        ?: defaultSegmentForMethod(state.method)
                    if (state.method == "extract" && seg == "source" && onNewExtractDraft != null) {
                        onNewExtractDraft()
                    }
                    controller.startNewSession(showNotice = true)
                },
                modifier = Modifier.testTag("forge_shell_new_btn"),
            ) {
                Icon(
                    HugeIcons.Add01,
                    stringResource(R.string.forge_shell_new_session),
                    modifier = Modifier.size(19.dp),
                )
            }

            IconButton(
                onClick = { controller.setMoreSheetOpen(true) },
                modifier = Modifier.testTag("forge_shell_more_btn"),
            ) {
                Icon(
                    HugeIcons.MoreVertical,
                    stringResource(R.string.more_options),
                    modifier = Modifier.size(19.dp),
                )
            }
        },
    )
}

// ---- Shell Body ----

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
    extractEmbeddedPage: ForgeEmbeddedPage? = null,
    blendRatioEmbeddedPage: ForgeEmbeddedPage? = null,
    onOpenSettings: () -> Unit = {},
    onOpenGuide: (() -> Unit)? = null,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val buffer = state.activeBuffer
    val work = buffer.work
    val steps = buffer.shownSteps
    val actions = resolveForgeActions(state.method, buffer, work)
    val currentRecordKey = buffer.record?.recordKey() ?: "${state.method}:${buffer.sessionId.orEmpty()}"
    val activeResult = remember(steps, buffer.localDraft.resultId, buffer.hydrationStates) {
        steps.resolveActiveResult(buffer.localDraft, buffer.hydrationStates)
    }
    var manualExpandedForKey by remember { mutableStateOf<String?>(null) }
    var seenResultId by remember(currentRecordKey) { mutableStateOf(activeResult?.id) }

    // Sources may have changed in the library or the editor since this page was last shown.
    LaunchedEffect(controller) { controller.onResume() }

    LaunchedEffect(route.method, route.sessionId) {
        controller.syncRoute(route.method, route.sessionId)
    }

    LaunchedEffect(pendingIncoming?.nonce) {
        if (pendingIncoming != null) {
            controller.acceptIncomingMaterial(pendingIncoming)
            onConsumeIncoming(pendingIncoming.nonce)
        }
    }

    // Collapse grid once when a brand-new result arrives (never fight manual re-expand).
    LaunchedEffect(currentRecordKey, activeResult?.id) {
        val nextId = activeResult?.id
        if (nextId != null && nextId != seenResultId) {
            seenResultId = nextId
            if (manualExpandedForKey != currentRecordKey && gridExpanded) {
                onGridExpandedChange(false)
            }
        }
    }

    val activeSegment = buffer.record?.segment?.ifBlank { defaultSegmentForMethod(state.method) }
        ?: defaultSegmentForMethod(state.method)
    val embeddedPage: ForgeEmbeddedPage? = when {
        state.method == "extract" && activeSegment == "source" -> extractEmbeddedPage
        state.method == "blend" && activeSegment == "ratio" -> blendRatioEmbeddedPage
        else -> null
    }

    val hydrationStates = buffer.hydrationStates
    val hydrationGate = buffer.hydrationGate
    val workUi = remember(
        work,
        buffer.record,
        buffer.projection,
        buffer.projecting,
        state.missingTarget,
        buffer.freshness,
        activeResult?.id,
        hydrationStates,
        hydrationGate,
    ) {
        // A projection of another version or of older picks would show text that is not what gets saved.
        val shownProjection = buffer.projection?.takeIf {
            buffer.projectionStepId == activeResult?.id &&
                it.editSeq == (buffer.record?.workFor(activeResult?.id)?.editSeq ?: 0L)
        }
        ForgeWorkUi(
            work = work,
            workFor = controller::workCopy,
            updateWork = controller::updateWorkCopy,
            projection = shownProjection,
            projecting = buffer.projecting,
            requestProjection = controller::requestProjection,
            missingTarget = state.missingTarget,
            consumeTarget = controller::consumeMissingTarget,
            onAnchor = { anchor ->
                controller.updateAnchor(anchor.copy(offset = buffer.record?.anchor?.offset ?: 0))
            },
            freshness = buffer.freshness,
            inspectStep = {
                controller.selectStep(it)
                controller.setStepsSheetOpen(true)
            },
            hydrationStates = hydrationStates,
            hydrationGate = hydrationGate,
            onRetryHydration = controller::retryFailedHydration,
        )
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val wide = maxWidth >= FORGE_WIDE_BREAKPOINT
        LaunchedEffect(wide) { onWideLayoutChanged(wide) }

        if (wide) {
            ForgeWideLayout(
                controller = controller,
                state = state,
                buffer = buffer,
                styles = styles,
                configDefaultModel = configDefaultModel,
                actions = actions,
                workUi = workUi,
                activeSegment = activeSegment,
                embeddedPage = embeddedPage,
                onExtract = onExtract,
                onFreeBlend = onFreeBlend,
                onTrial = onTrial,
                onCopyText = onCopyText,
            )
        } else {
            ForgeNarrowLayout(
                controller = controller,
                state = state,
                buffer = buffer,
                styles = styles,
                configDefaultModel = configDefaultModel,
                actions = actions,
                workUi = workUi,
                gridExpanded = gridExpanded,
                currentRecordKey = currentRecordKey,
                onManualExpand = {
                    manualExpandedForKey = currentRecordKey
                    onGridExpandedChange(true)
                },
                onCollapseGrid = {
                    manualExpandedForKey = null
                    onGridExpandedChange(false)
                },
                activeSegment = activeSegment,
                embeddedPage = embeddedPage,
                onExtract = onExtract,
                onFreeBlend = onFreeBlend,
                onTrial = onTrial,
                onCopyText = onCopyText,
            )
        }
    }

    // Single active bottom sheet at any moment.
    ForgeShellActiveSheet(
        controller = controller,
        state = state,
        buffer = buffer,
        styles = styles,
        settings = settings,
        configDefaultModel = configDefaultModel,
        furnaceItemCount = furnaceItemCount,
        onCopyText = onCopyText,
        onOpenProviders = onOpenProviders,
        onOpenSettings = onOpenSettings,
        onOpenFreeBlend = onFreeBlend,
        onOpenGuide = onOpenGuide,
    )
}

@Composable
private fun ForgeNarrowLayout(
    controller: ForgeShellController,
    state: ForgeShellUiState,
    buffer: ForgeMethodBuffer,
    styles: List<DistillStyleSummary>,
    configDefaultModel: DistillModelSelection?,
    actions: ForgeActions,
    workUi: ForgeWorkUi,
    gridExpanded: Boolean,
    currentRecordKey: String,
    onManualExpand: () -> Unit,
    onCollapseGrid: () -> Unit,
    activeSegment: String,
    embeddedPage: ForgeEmbeddedPage?,
    onExtract: () -> Unit,
    onFreeBlend: () -> Unit,
    onTrial: (String) -> Unit,
    onCopyText: (String) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    Column(modifier = Modifier.fillMaxSize()) {
        // Layer 2: Pinned method row / 3x3 grid below top bar.
        ForgeMethodHeader(
            method = state.method,
            expanded = gridExpanded,
            runningMethods = state.methodStatus.runningMethods,
            attentionMethods = state.methodStatus.attentionMethods,
            onSelectMethod = { selected ->
                if (selected == state.method) {
                    onCollapseGrid()
                } else {
                    controller.selectMethod(selected)
                    onCollapseGrid()
                }
            },
            onExpand = {
                focusManager.clearFocus()
                keyboard?.hide()
                onManualExpand()
            },
        )

        // Method-level segment bar (Extract / Blend) pinned above scroll.
        ForgeMethodSegmentRow(
            method = state.method,
            activeSegment = activeSegment,
            onSelectSegment = controller::setSegment,
        )

        // Layer 3 + Layer 4: Content (independent scroll) + Fixed bottom bar.
        if (embeddedPage != null) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .onFocusChanged { if (it.hasFocus && gridExpanded) onCollapseGrid() },
            ) {
                embeddedPage.content()
            }
            embeddedPage.bottomBar()
        } else {
            ForgeShellScrollablePane(
                controller = controller,
                state = state,
                buffer = buffer,
                styles = styles,
                actions = actions,
                workUi = workUi,
                recordKey = currentRecordKey,
                onContentFocus = { if (gridExpanded) onCollapseGrid() },
                onExtract = onExtract,
                onFreeBlend = onFreeBlend,
                onTrial = onTrial,
                onCopyText = onCopyText,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
            ForgeBottomActionBar(
                controller = controller,
                state = state,
                buffer = buffer,
                configDefaultModel = configDefaultModel,
                actions = actions,
            )
        }
    }
}

@Composable
private fun ForgeWideLayout(
    controller: ForgeShellController,
    state: ForgeShellUiState,
    buffer: ForgeMethodBuffer,
    styles: List<DistillStyleSummary>,
    configDefaultModel: DistillModelSelection?,
    actions: ForgeActions,
    workUi: ForgeWorkUi,
    activeSegment: String,
    embeddedPage: ForgeEmbeddedPage?,
    onExtract: () -> Unit,
    onFreeBlend: () -> Unit,
    onTrial: (String) -> Unit,
    onCopyText: (String) -> Unit,
) {
    val currentRecordKey = buffer.record?.recordKey() ?: "${state.method}:${buffer.sessionId.orEmpty()}"
    Row(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .widthIn(min = 248.dp, max = 312.dp)
                .fillMaxHeight()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            DistillForgeGrid(
                selected = state.method,
                onSelect = { controller.selectMethod(it) },
                wide = true,
                runningMethods = state.methodStatus.runningMethods,
                attentionMethods = state.methodStatus.attentionMethods,
            )
            ForgeWideHistoryPane(
                currentMethod = state.method,
                activeSessionId = buffer.sessionId,
                summaries = state.summaries,
                sessionStatuses = state.methodStatus.sessionStatus,
                onSelectSession = controller::openSession,
                onOpenAllHistory = { controller.setHistorySheetOpen(true) },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        }

        VerticalDivider(
            thickness = 0.65.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 720.dp)
                    .fillMaxSize(),
            ) {
                ForgeMethodSegmentRow(
                    method = state.method,
                    activeSegment = activeSegment,
                    onSelectSegment = controller::setSegment,
                )
                if (embeddedPage != null) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    ) {
                        embeddedPage.content()
                    }
                    embeddedPage.bottomBar()
                } else {
                    ForgeShellScrollablePane(
                        controller = controller,
                        state = state,
                        buffer = buffer,
                        styles = styles,
                        actions = actions,
                        workUi = workUi,
                        recordKey = currentRecordKey,
                        onContentFocus = {},
                        onExtract = onExtract,
                        onFreeBlend = onFreeBlend,
                        onTrial = onTrial,
                        onCopyText = onCopyText,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                    ForgeBottomActionBar(
                        controller = controller,
                        state = state,
                        buffer = buffer,
                        configDefaultModel = configDefaultModel,
                        actions = actions,
                    )
                }
            }
        }
    }
}

@Composable
private fun ForgeMethodHeader(
    method: String,
    expanded: Boolean,
    runningMethods: Set<String>,
    attentionMethods: Set<String>,
    onSelectMethod: (String) -> Unit,
    onExpand: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        if (expanded) {
            DistillForgeGrid(
                selected = method,
                onSelect = onSelectMethod,
                wide = false,
                runningMethods = runningMethods,
                attentionMethods = attentionMethods,
            )
        } else {
            DistillForgeMethodRow(
                method = method,
                onExpand = onExpand,
                running = method in runningMethods,
                attention = method in attentionMethods,
            )
        }
    }
}

@Composable
private fun ForgeMethodSegmentRow(
    method: String,
    activeSegment: String,
    onSelectSegment: (String) -> Unit,
) {
    val segments: List<Pair<String, String>> = when (method) {
        "extract" -> listOf(
            "source" to stringResource(R.string.forge_shell_act_extract_source),
            "evidence" to stringResource(R.string.forge_shell_act_extract_evidence),
        )
        "blend" -> listOf(
            "primary" to stringResource(R.string.forge_shell_act_blend_primary),
            "ratio" to stringResource(R.string.forge_shell_act_blend_ratio),
        )
        else -> return
    }
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(bottom = 6.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(colors.surfaceContainerHigh)
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        segments.forEach { (segKey, label) ->
            val selected = activeSegment == segKey
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 32.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (selected) colors.primaryContainer else colors.surfaceContainerHigh)
                    .clickable { onSelectSegment(segKey) }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .testTag("forge_segment_$segKey"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ForgeShellScrollablePane(
    controller: ForgeShellController,
    state: ForgeShellUiState,
    buffer: ForgeMethodBuffer,
    styles: List<DistillStyleSummary>,
    actions: ForgeActions,
    workUi: ForgeWorkUi,
    recordKey: String,
    onContentFocus: () -> Unit,
    onExtract: () -> Unit,
    onFreeBlend: () -> Unit,
    onTrial: (String) -> Unit,
    onCopyText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val steps = buffer.shownSteps
    val hydrationBlocked = workUi.hydrationGate.isBlocked
    val busy = state.commandBusy || buffer.hasActiveRun || hydrationBlocked

    key(recordKey) {
        val latestBuffer by rememberUpdatedState(buffer)
        val initialOffset = remember(recordKey) { buffer.record?.anchor?.offset ?: 0 }
        val scrollState = rememberScrollState(initial = initialOffset)

        // Restore persisted scroll offset once when an existing record finishes hydrating.
        LaunchedEffect(recordKey, buffer.isLoaded) {
            val target = latestBuffer.record?.anchor?.offset ?: 0
            if (!buffer.isLoaded || target <= 0 || scrollState.value != 0) return@LaunchedEffect
            // Steps are read one by one, so wait until the content is tall enough to scroll there.
            withTimeoutOrNull(2_000L) {
                snapshotFlow { scrollState.maxValue }.first { it >= target && it != Int.MAX_VALUE }
            } ?: return@LaunchedEffect
            if (scrollState.value == 0 && latestBuffer.presentStepId == null) scrollState.scrollTo(target)
        }

        // Persist anchor only when scrolling stops, never per-frame.
        LaunchedEffect(recordKey, scrollState) {
            snapshotFlow { scrollState.isScrollInProgress }
                .distinctUntilChanged()
                .filter { !it }
                .drop(1)
                .collect {
                    val curAnchor = latestBuffer.record?.anchor ?: ForgeAnchor()
                    if (curAnchor.offset != scrollState.value) {
                        controller.updateAnchor(curAnchor.copy(offset = scrollState.value), recordKey)
                    }
                }
        }

        // The controller names a step here only when a run just delivered it and the user changed nothing meanwhile.
        LaunchedEffect(recordKey, buffer.presentStepId) {
            val arrivedId = buffer.presentStepId ?: return@LaunchedEffect
            scrollState.animateScrollTo(0)
            controller.markResultPresented(arrivedId)
        }

        Column(
            modifier = modifier
                .verticalScroll(scrollState)
                .onFocusChanged { if (it.hasFocus) onContentFocus() }
                .padding(horizontal = 12.dp)
                .padding(top = 4.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ForgeStatusNotices(
                controller = controller,
                state = state,
                buffer = buffer,
                actions = actions,
                onCopyText = onCopyText,
            )

            if (!buffer.hasActiveRun && steps.isNotEmpty()) {
                ForgeRunRetryStrip(
                    buffer = buffer,
                    steps = buffer.mergedSteps,
                    busy = busy,
                    onInspect = { controller.setStepsSheetOpen(true) },
                    onRetrySteps = { runId, ids, nonStream ->
                        controller.requestRetry(runId = runId, stepIds = ids, nonStream = nonStream)
                    },
                )
            }

            if (!buffer.isLoaded) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (buffer.loadingSession) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    } else {
                        TextButton(onClick = { controller.selectMethod(state.method) }) {
                            Text(stringResource(R.string.forge_shell_bar_save_retry))
                        }
                    }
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
                    ui = workUi,
                )
            }
        }
    }
}

// ---- In-place notices and error card ----

@Composable
private fun ForgeStatusNotices(
    controller: ForgeShellController,
    state: ForgeShellUiState,
    buffer: ForgeMethodBuffer,
    actions: ForgeActions,
    onCopyText: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme

    // New draft arrived while user was editing or viewing an older version.
    if (buffer.newResultBannerStepId != null) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = colors.primaryContainer.copy(alpha = 0.65f),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("forge_shell_new_result_banner"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.forge_shell_bar_new_draft_arrived),
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onPrimaryContainer,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = controller::viewArrivedResult,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(stringResource(R.string.forge_shell_bar_view_new_draft))
                }
                if (buffer.shownSteps.resolveActiveResult(buffer.localDraft, buffer.hydrationStates) != null) {
                    TextButton(
                        onClick = controller::dismissArrivedResultBanner,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(stringResource(R.string.forge_shell_bar_keep_editing))
                    }
                }
            }
        }
    }

    // R-Beta S-2: Visible loading / retry gate when required steps are not yet hydrated.
    val hydrationGate = buffer.hydrationGate
    if (hydrationGate.isBlocked) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = if (hydrationGate.hasFailure) {
                colors.errorContainer.copy(alpha = 0.65f)
            } else {
                colors.surfaceContainerHigh
            },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("forge_shell_hydration_gate_banner"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!hydrationGate.hasFailure) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                }
                Text(
                    text = stringResource(
                        if (hydrationGate.hasFailure) R.string.forge_shell_history_status_failed
                        else R.string.forge_shell_preview_loading,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (hydrationGate.hasFailure) colors.onErrorContainer else colors.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (hydrationGate.hasFailure) {
                    TextButton(
                        onClick = controller::retryFailedHydration,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(stringResource(R.string.forge_shell_bar_save_retry))
                    }
                }
            }
        }
    }

    // Local work-copy disk write failure (never silent!).
    if (buffer.workCopySaveError) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = colors.errorContainer.copy(alpha = 0.65f),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.forge_shell_bar_workcopy_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onErrorContainer,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = controller::retryWorkCopySave,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(stringResource(R.string.forge_shell_bar_save_retry))
                }
                TextButton(
                    onClick = {
                        val copyText = listOf(
                            buffer.localDraft.intent,
                            buffer.localDraft.direction,
                            buffer.localDraft.keep,
                            buffer.localDraft.feedback,
                            buffer.work.editsByBlock.values.joinToString("\n\n"),
                        ).filter { it.isNotBlank() }.joinToString("\n\n")
                        if (copyText.isNotBlank()) onCopyText(copyText)
                    },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(stringResource(R.string.forge_shell_step_copy))
                }
            }
        }
    }

    // Restore generation changed notice.
    if (buffer.generationStale) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = colors.errorContainer.copy(alpha = 0.7f),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("forge_shell_generation_banner"),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.forge_shell_generation_banner),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onErrorContainer,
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

    // Isolated pre-restore local copies available for manual inspection.
    if (state.isolatedCopies.isNotEmpty() && !buffer.generationStale) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = colors.surfaceContainerLow,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { controller.setRecoverySheetOpen(true) },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.forge_shell_bar_isolated_recovery),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = stringResource(R.string.forge_shell_conflict_review),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primary,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }

    // Draft version conflict notice.
    if (buffer.conflict != null) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = colors.errorContainer.copy(alpha = 0.7f),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("forge_shell_conflict_banner"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(HugeIcons.Alert02, null, modifier = Modifier.size(16.dp), tint = colors.error)
                Text(
                    text = stringResource(R.string.forge_shell_conflict_banner),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onErrorContainer,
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

    // Stale analysis notice (old result stays readable/saveable; points directly to cause).
    val freshness = buffer.freshness
    if (freshness != null && !freshness.fresh && (state.method == "blend" || state.method == "temper")) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = colors.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(freshness.reasonLabelRes()),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                val reanalyze = reanalyzeCommand(state.method, buffer.localDraft, buffer.shownSteps)
                val reanalyzeAction = ForgeAction(
                    label = reanalyzeLabel(reanalyze),
                    verb = "runs",
                    command = reanalyze,
                )
                TextButton(
                    onClick = { controller.dispatch(reanalyzeAction) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(reanalyzeAction.label)
                }
            }
        }
    }

    // In-place expandable error card (type on surface, reason + action on tap, never raw error codes).
    if (buffer.errorCode != null || buffer.errorMessage != null) {
        ForgeErrorAlertCard(
            errorCode = buffer.errorCode,
            httpStatus = buffer.errorHttpStatus,
            canRetryNonStream = buffer.errorCanRetryNonStream,
            onAction = { actionKind ->
                handleErrorPresentationAction(
                    actionKind = actionKind,
                    controller = controller,
                    state = state,
                    buffer = buffer,
                    actions = actions,
                )
            },
            onDismiss = controller::dismissError,
        )
    }
}

private fun handleErrorPresentationAction(
    actionKind: String,
    controller: ForgeShellController,
    state: ForgeShellUiState,
    buffer: ForgeMethodBuffer,
    actions: ForgeActions,
) {
    when (actionKind) {
        "model" -> controller.setModelsSheetOpen(true)
        "range" -> controller.triggerMissingTarget(ForgeMissingTarget("sources"), null)
        "analyze" -> controller.executeCommand(
            "runs",
            reanalyzeCommand(state.method, buffer.localDraft, buffer.shownSteps),
        )
        "review" -> controller.setStepsSheetOpen(true)
        "retry" -> {
            val runId = buffer.steps.lastOrNull { it.isRetryableStatus() }?.runId
            if (runId != null) controller.requestRetry(runId = runId, nonStream = false)
            else controller.dispatch(actions.primary)
        }
        "retryNonStream" -> {
            val runId = buffer.steps.lastOrNull { it.isRetryableStatus() }?.runId
            if (runId != null) controller.requestRetry(runId = runId, nonStream = true)
            else controller.setStepsSheetOpen(true)
        }
        "conflict" -> {
            if (buffer.conflict != null) controller.openConflictDialog()
            else controller.saveNow()
        }
        "reload" -> controller.reloadAfterGenerationChange()
        "confirm" -> {
            val runId = buffer.steps.lastOrNull { it.status == "unconfirmed" }?.runId
            if (runId != null) {
                val ids = buffer.mergedSteps.filter { it.runId == runId && it.status == "unconfirmed" }.map { it.id }
                controller.requestRetry(runId = runId, stepIds = ids, nonStream = false)
            } else {
                controller.setStepsSheetOpen(true)
            }
        }
        else -> controller.setStepsSheetOpen(true)
    }
}

@Composable
private fun ForgeErrorAlertCard(
    errorCode: String?,
    httpStatus: Int?,
    canRetryNonStream: Boolean,
    onAction: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val presentation = remember(errorCode, httpStatus, canRetryNonStream) {
        ForgePresentation.errorPresentation(
            code = errorCode,
            httpStatus = httpStatus,
            canRetryNonStream = canRetryNonStream,
        )
    }
    var expanded by remember(errorCode, httpStatus) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = colors.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("forge_shell_error_banner"),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(colors.error),
                )
                Text(
                    text = stringResource(presentation.titleRes),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = stringResource(
                        if (expanded) R.string.forge_shell_error_collapse
                        else R.string.forge_shell_error_what_to_do,
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primary,
                    fontWeight = FontWeight.Medium,
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(22.dp),
                ) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.forge_shell_close), modifier = Modifier.size(14.dp))
                }
            }
            if (expanded) {
                Text(
                    text = stringResource(presentation.reasonRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = { onAction(presentation.action) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = stringResource(presentation.actionRes),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }
    }
}

// ---- Run Retry Strip ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeRunRetryStrip(
    buffer: ForgeMethodBuffer,
    steps: List<ForgeStep>,
    busy: Boolean,
    onInspect: () -> Unit,
    onRetrySteps: (runId: String, stepIds: List<String>, nonStream: Boolean) -> Unit,
) {
    val latestRunId = buffer.activeRunId ?: steps.lastOrNull()?.runId ?: return
    val runSteps = remember(steps, latestRunId) { steps.filter { it.runId == latestRunId } }
    if (runSteps.isEmpty()) return

    val latestUnitSteps = remember(runSteps) {
        runSteps.groupBy { it.unitKey }.values.map { list -> list.maxBy { it.attempt } }
    }
    val failedOrStopped = latestUnitSteps.filter { it.status == "failed" || it.status == "stopped" }
    val unconfirmedSteps = latestUnitSteps.filter { it.status == "unconfirmed" }
    val incompletePartial = latestUnitSteps.filter { it.status == "partial" && it.effectiveAssessment().incomplete }
    if (failedOrStopped.isEmpty() && unconfirmedSteps.isEmpty() && incompletePartial.isEmpty()) return

    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = colors.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("forge_shell_run_status_bar"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (failedOrStopped.isNotEmpty()) {
                    ForgeMiniBadge(
                        text = stringResource(R.string.forge_shell_run_summary_failed, failedOrStopped.size),
                        isError = true,
                    )
                }
                if (unconfirmedSteps.isNotEmpty()) {
                    ForgeMiniBadge(
                        text = stringResource(R.string.forge_shell_run_summary_unconfirmed, unconfirmedSteps.size),
                        isError = true,
                    )
                }
                if (incompletePartial.isNotEmpty()) {
                    ForgeMiniBadge(
                        text = stringResource(R.string.forge_shell_run_summary_partial, incompletePartial.size),
                        isError = false,
                    )
                }
            }
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (failedOrStopped.isNotEmpty()) {
                        FilledTonalButton(
                            onClick = { onRetrySteps(latestRunId, failedOrStopped.map { it.id }, false) },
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
                            onClick = { onRetrySteps(latestRunId, unconfirmedSteps.map { it.id }, false) },
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("forge_shell_retry_unconfirmed_btn"),
                        ) {
                            Icon(HugeIcons.Alert02, null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.forge_shell_retry_unconfirmed), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (incompletePartial.isNotEmpty()) {
                        OutlinedButton(
                            onClick = { onRetrySteps(latestRunId, incompletePartial.map { it.id }, false) },
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(stringResource(R.string.forge_shell_retry_partial), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    TextButton(
                        onClick = onInspect,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                    ) {
                        Text(stringResource(R.string.forge_shell_bar_process), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

// ---- Layer 4: Fixed Bottom Action Bar (28dp status row + 40dp buttons row) ----

@Composable
private fun ForgeBottomActionBar(
    controller: ForgeShellController,
    state: ForgeShellUiState,
    buffer: ForgeMethodBuffer,
    configDefaultModel: DistillModelSelection?,
    actions: ForgeActions,
) {
    val colors = MaterialTheme.colorScheme
    val finishes = LocalFinishes.current
    val isRunning = actions.status is ForgeBarState.Running

    Surface(
        color = finishes.linen,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("forge_shell_bottom_bar"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (isRunning) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                    color = colors.primary,
                    trackColor = colors.outlineVariant.copy(alpha = 0.6f),
                )
            } else {
                HorizontalDivider(
                    thickness = 0.65.dp,
                    color = colors.outlineVariant.copy(alpha = 0.7f),
                )
            }

            // Status row: 28dp base height (grows cleanly on large font sizes).
            ForgeBottomStatusLine(
                controller = controller,
                buffer = buffer,
                configDefaultModel = configDefaultModel,
                actions = actions,
            )

            // Action buttons row: 40dp height buttons, single horizontal row.
            val hydrationBlocked = buffer.hydrationGate.isBlocked
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val secondaryAction = actions.secondary.firstOrNull()
                if (secondaryAction != null && !isRunning) {
                    val secDimmed = secondaryAction.missingTarget != null || hydrationBlocked
                    Surface(
                        onClick = { controller.dispatch(secondaryAction) },
                        enabled = !state.commandBusy && !hydrationBlocked,
                        shape = RoundedCornerShape(8.dp),
                        color = colors.surfaceContainerHigh,
                        contentColor = colors.onSurface,
                        modifier = Modifier
                            .heightIn(min = 40.dp)
                            .alpha(if (secDimmed) 0.55f else 1f)
                            .testTag("forge_bottom_secondary_btn"),
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 13.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = secondaryAction.label,
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                val moreActions = if (isRunning) emptyList() else actions.secondary.drop(1)
                if (moreActions.isNotEmpty()) {
                    var moreOpen by remember { mutableStateOf(false) }
                    Box {
                        IconButton(
                            onClick = { moreOpen = true },
                            enabled = !state.commandBusy && !hydrationBlocked,
                            modifier = Modifier.size(40.dp).testTag("forge_bottom_more_btn"),
                        ) {
                            Icon(HugeIcons.MoreVertical, stringResource(R.string.more_options), modifier = Modifier.size(19.dp))
                        }
                        DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                            moreActions.forEach { action ->
                                DropdownMenuItem(
                                    text = { Text(action.label) },
                                    onClick = {
                                        moreOpen = false
                                        controller.dispatch(action)
                                    },
                                )
                            }
                        }
                    }
                }

                val primary = actions.primary
                val primaryDimmed = (primary.missingTarget != null || hydrationBlocked) && !isRunning
                val primaryBg = if (isRunning) colors.surfaceContainerHigh else finishes.action
                val primaryFg = if (isRunning) colors.onSurface else finishes.actionInk
                val primaryA11y = if (primaryDimmed && !primary.hint.isNullOrBlank()) {
                    "${primary.label}, ${primary.hint}"
                } else {
                    primary.label
                }
                Surface(
                    onClick = { controller.dispatch(primary) },
                    enabled = if (isRunning) true else (!state.commandBusy && !hydrationBlocked),
                    shape = RoundedCornerShape(8.dp),
                    color = primaryBg,
                    contentColor = primaryFg,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 40.dp)
                        .alpha(if (primaryDimmed) 0.5f else 1f)
                        .semantics {
                            role = Role.Button
                            contentDescription = primaryA11y
                        }
                        .testTag(if (isRunning) "forge_shell_stop_btn" else "forge_bottom_primary_btn"),
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = primary.label,
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ForgeBottomStatusLine(
    controller: ForgeShellController,
    buffer: ForgeMethodBuffer,
    configDefaultModel: DistillModelSelection?,
    actions: ForgeActions,
) {
    val colors = MaterialTheme.colorScheme
    val status = actions.status
    val textStyle = MaterialTheme.typography.labelSmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 28.dp)
            .padding(start = 12.dp, end = 12.dp, top = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        when {
            status is ForgeBarState.Running -> {
                ForgeRunningStatusText(
                    buffer = buffer,
                    running = status,
                    onInspect = { controller.setStepsSheetOpen(true) },
                    modifier = Modifier.weight(1f),
                )
            }
            buffer.generationStale -> {
                Text(
                    text = stringResource(R.string.forge_shell_bar_generation_short),
                    style = textStyle,
                    color = colors.error,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { controller.reloadAfterGenerationChange() },
                )
            }
            buffer.conflict != null -> {
                Text(
                    text = stringResource(R.string.forge_shell_bar_conflict_short),
                    style = textStyle,
                    color = colors.error,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { controller.openConflictDialog() },
                )
            }
            buffer.workCopySaveError -> {
                Text(
                    text = stringResource(R.string.forge_shell_bar_save_failed),
                    style = textStyle,
                    color = colors.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = stringResource(R.string.forge_shell_bar_save_retry),
                    style = textStyle,
                    color = colors.primary,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.clickable { controller.retryWorkCopySave() },
                )
            }
            status is ForgeBarState.Missing -> {
                Text(
                    text = status.hint,
                    style = textStyle,
                    color = colors.primary,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { controller.triggerMissingTarget(status.target, status.hint) }
                        .testTag("forge_bottom_missing_link"),
                )
            }
            buffer.projecting -> {
                Text(
                    text = stringResource(R.string.forge_shell_bar_projecting),
                    style = textStyle,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            actions.primary.verb == "assistant" -> {
                Text(
                    text = stringResource(R.string.forge_shell_bar_saved_status),
                    style = textStyle,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (buffer.mergedSteps.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.forge_shell_bar_process),
                        style = textStyle,
                        color = colors.primary,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.clickable { controller.setStepsSheetOpen(true) },
                    )
                }
            }
            actions.primary.verb in setOf("save-visible", "copy-draft") -> {
                Text(
                    text = stringResource(R.string.forge_shell_bar_done_status),
                    style = textStyle,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (actions.previews.isNotEmpty()) {
                    val previewTarget = actions.previews.first()
                    Text(
                        text = stringResource(R.string.forge_shell_bar_send_preview),
                        style = textStyle,
                        color = colors.primary,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.clickable { controller.openPreview(previewTarget, actions.previews) },
                    )
                }
                if (buffer.mergedSteps.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.forge_shell_bar_process),
                        style = textStyle,
                        color = colors.primary,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.clickable { controller.setStepsSheetOpen(true) },
                    )
                }
            }
            status is ForgeBarState.Ready -> {
                val modelLabel = buffer.localDraft.model?.modelName?.takeIf { it.isNotBlank() }
                    ?: configDefaultModel?.modelName?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.forge_shell_model_follow_default)
                val previewTarget = actions.previews.firstOrNull() ?: actions.primary
                val cachedMatches = buffer.cachedPreview != null &&
                    buffer.cachedPreviewAction == previewTarget.command.action
                val count = if (cachedMatches) buffer.cachedPreview?.count else status.count
                val reusable = if (cachedMatches) buffer.cachedPreview?.reusable ?: 0 else status.reusable

                Text(
                    text = "$modelLabel ⌄",
                    style = textStyle,
                    color = colors.primary,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .clickable { controller.setModelsSheetOpen(true) }
                        .testTag("forge_bottom_model_link"),
                )

                Text(text = "·", style = textStyle, color = colors.onSurfaceVariant)

                val estimateLabel = when {
                    count == null -> stringResource(R.string.forge_shell_bar_requests_check)
                    count == 0 -> stringResource(R.string.forge_shell_bar_requests_local)
                    reusable > 0 -> stringResource(R.string.forge_shell_bar_requests_approx_reuse, count, reusable)
                    else -> stringResource(R.string.forge_shell_bar_requests_approx, count)
                }
                Text(
                    text = estimateLabel,
                    style = textStyle,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .clickable(enabled = actions.previews.isNotEmpty()) {
                            controller.openPreview(previewTarget, actions.previews)
                        }
                        .testTag("forge_bottom_estimate_link"),
                )

                if (actions.previews.isNotEmpty()) {
                    Text(text = "·", style = textStyle, color = colors.onSurfaceVariant)
                    Text(
                        text = stringResource(R.string.forge_shell_bar_send_preview),
                        style = textStyle,
                        color = colors.primary,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        modifier = Modifier
                            .clickable { controller.openPreview(previewTarget, actions.previews) }
                            .testTag("forge_bottom_preview_link"),
                    )
                }
                Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun ForgeRunningStatusText(
    buffer: ForgeMethodBuffer,
    running: ForgeBarState.Running,
    onInspect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val startMs = buffer.runStartedElapsedMs ?: remember(running.runId) { SystemClock.elapsedRealtime() }
    var elapsedSec by remember(running.runId, startMs) {
        mutableLongStateOf(((SystemClock.elapsedRealtime() - startMs) / 1000L).coerceAtLeast(0L))
    }
    LaunchedEffect(running.runId, startMs) {
        while (true) {
            elapsedSec = ((SystemClock.elapsedRealtime() - startMs) / 1000L).coerceAtLeast(0L)
            delay(1000L)
        }
    }

    val steps = buffer.mergedSteps
    val runSteps = remember(steps, running.runId) { steps.filter { it.runId == running.runId } }
    val latestByUnit = remember(runSteps) {
        runSteps.groupBy { it.unitKey }.values.map { list -> list.maxBy { it.attempt } }
    }
    val doneUnits = latestByUnit.count { it.status == "done" || it.status == "partial" }
    val activeStep = steps.firstOrNull { it.id == running.stepId }
        ?: latestByUnit.lastOrNull { it.isActiveStatus() }
    val stepName = activeStep?.let { stringResource(forgeStepKindLabelRes(it.kind)) }
        ?: stringResource(R.string.forge_shell_status_running)

    val liveChars = buffer.liveTail?.takeIf { it.stepId == activeStep?.id }?.total
        ?: activeStep?.total
        ?: 0
    val liveBlockName = buffer.liveTail?.text?.let { tail ->
        LIVE_HEADING_REGEX.findAll(tail).lastOrNull()?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    val lineText = when {
        running.total > 1 -> stringResource(
            R.string.forge_shell_bar_running_multi,
            stepName,
            doneUnits,
            running.total,
            elapsedSec,
        )
        liveChars > 0 -> stringResource(
            R.string.forge_shell_bar_running_chars,
            liveBlockName ?: stepName,
            liveChars,
            elapsedSec,
        )
        else -> stringResource(
            R.string.forge_shell_bar_running_waiting,
            stepName,
            elapsedSec,
        )
    }

    Text(
        text = lineText,
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.clickable(onClick = onInspect),
    )
}

@Composable
private fun ForgeMiniBadge(text: String, isError: Boolean) {
    Surface(
        shape = RoundedCornerShape(4.dp),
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

// ---- Wide-Screen Side History List ----

@Composable
private fun ForgeWideHistoryPane(
    currentMethod: String,
    activeSessionId: String?,
    summaries: List<ForgeSummary>,
    sessionStatuses: Map<String, String>,
    onSelectSession: (ForgeSummary) -> Unit,
    onOpenAllHistory: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val items = remember(summaries) { summaries.filter { it.deletedAt == null }.take(12) }
    val colors = MaterialTheme.colorScheme

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.forge_shell_history),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            TextButton(
                onClick = onOpenAllHistory,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
            ) {
                Text(stringResource(R.string.forge_shell_history_tab_all), style = MaterialTheme.typography.labelSmall)
            }
        }
        if (items.isEmpty()) {
            Text(
                text = stringResource(R.string.forge_shell_history_empty),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        } else {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
            ) {
                items.forEachIndexed { idx, item ->
                    if (idx > 0) {
                        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.6f))
                    }
                    ForgeHistoryRowItem(
                        context = context,
                        item = item,
                        isCurrent = item.id == activeSessionId,
                        status = if (item.activeRunId != null) "running" else sessionStatuses[item.id] ?: "draft",
                        isTrash = false,
                        onClick = { onSelectSession(item) },
                        onDiscard = null,
                        onRestore = null,
                    )
                }
            }
        }
    }
}

// ---- Single Active ModalBottomSheet Dispatcher ----

@Composable
private fun ForgeShellActiveSheet(
    controller: ForgeShellController,
    state: ForgeShellUiState,
    buffer: ForgeMethodBuffer,
    styles: List<DistillStyleSummary>,
    settings: Settings,
    configDefaultModel: DistillModelSelection?,
    furnaceItemCount: Int,
    onCopyText: (String) -> Unit,
    onOpenProviders: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenFreeBlend: () -> Unit,
    onOpenGuide: (() -> Unit)?,
) {
    when {
        state.retryConfirm != null -> {
            ForgeUnconfirmedRetrySheet(
                state = state.retryConfirm,
                draft = buffer.localDraft,
                onConfirm = controller::confirmUnconfirmedRetry,
                onDismiss = controller::dismissRetryConfirm,
            )
        }
        state.transferPlacement != null -> {
            ForgeTransferPlacementSheet(
                state = state.transferPlacement,
                styles = styles,
                onSelectPrimary = controller::selectTransferPrimary,
                onConfirm = controller::confirmTransferPlacement,
                onDismiss = controller::dismissTransferPlacement,
            )
        }
        state.incomingPlacement != null -> {
            val incoming = state.incomingPlacement
            val hasExisting = controller.hasExistingTargetSession(incoming.targetMethod)
            ForgeIncomingMaterialSheet(
                state = incoming,
                targetHasExisting = hasExisting,
                onTargetMethodChange = controller::setIncomingTargetMethod,
                onStartNew = { controller.applyIncomingAsNew(incoming.material, incoming.targetMethod) },
                onAppendCurrent = { controller.applyIncomingToCurrent(incoming.material, incoming.targetMethod, asPrimary = false) },
                onReplacePrimary = { controller.applyIncomingToCurrent(incoming.material, incoming.targetMethod, asPrimary = true) },
                onReplaceSingle = { controller.applyIncomingToCurrent(incoming.material, incoming.targetMethod, replaceSingle = true) },
                onDismiss = controller::dismissIncomingPlacement,
            )
        }
        buffer.conflict?.dialogOpen == true -> {
            ForgeDraftConflictSheet(
                conflict = buffer.conflict.copy(localDraft = buffer.localDraft),
                onKeepMine = controller::resolveConflictKeepMine,
                onUseRemote = controller::resolveConflictUseRemote,
                onSaveAsNew = controller::resolveConflictSaveAsNew,
                onContinueEditing = controller::dismissConflictDialog,
            )
        }
        state.previewDialog != null -> {
            ForgePreviewSheet(
                state = state.previewDialog,
                draft = buffer.localDraft,
                steps = buffer.mergedSteps,
                onSwitchAction = controller::switchPreviewAction,
                onConfirmRun = controller::confirmPreviewAndRun,
                onDismiss = controller::dismissPreviewDialog,
            )
        }
        state.stepsSheetOpen -> {
            ForgeStepsInspectorSheet(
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
        state.modelsSheetOpen -> {
            ForgeModelsSheet(
                method = state.method,
                draft = buffer.localDraft,
                settings = settings,
                configDefaultModel = configDefaultModel,
                onDraftChange = controller::onDraftChange,
                onOpenProviders = {
                    controller.setModelsSheetOpen(false)
                    onOpenProviders()
                },
                onDismiss = { controller.setModelsSheetOpen(false) },
            )
        }
        state.historySheetOpen -> {
            ForgeHistorySheet(
                currentMethod = state.method,
                activeSessionId = buffer.sessionId,
                summaries = state.summaries,
                trashSummaries = state.trashSummaries,
                sessionStatuses = state.methodStatus.sessionStatus,
                loadingTrash = state.loadingTrash,
                onSelectSession = controller::openSession,
                onNewSession = { controller.startNewSession(state.method, showNotice = true) },
                onDiscardSession = controller::discardSession,
                onRestoreSession = controller::restoreSession,
                onDismiss = { controller.setHistorySheetOpen(false) },
            )
        }
        state.recoverySheetOpen -> {
            ForgeRecoverySheet(
                copies = state.isolatedCopies,
                onCopyText = onCopyText,
                onOpenAsNew = { copy ->
                    controller.setRecoverySheetOpen(false)
                    controller.copyIsolatedToNewSession(copy)
                },
                onDelete = controller::deleteIsolatedCopy,
                onDismiss = { controller.setRecoverySheetOpen(false) },
            )
        }
        state.moreSheetOpen -> {
            ForgeMoreSheet(
                hasSteps = buffer.mergedSteps.isNotEmpty(),
                furnaceItemCount = furnaceItemCount,
                isolatedCount = state.isolatedCopies.size,
                hasGuide = onOpenGuide != null,
                onOpenSettings = {
                    controller.setMoreSheetOpen(false)
                    onOpenSettings()
                },
                onOpenProcess = {
                    controller.setStepsSheetOpen(true)
                },
                onOpenFreeBlend = {
                    controller.setMoreSheetOpen(false)
                    onOpenFreeBlend()
                },
                onOpenRecovery = {
                    controller.setRecoverySheetOpen(true)
                },
                onOpenGuide = {
                    controller.setMoreSheetOpen(false)
                    onOpenGuide?.invoke()
                },
                onDismiss = { controller.setMoreSheetOpen(false) },
            )
        }
    }
}

// ---- Sheet: More ----

@Composable
private fun ForgeMoreSheet(
    hasSteps: Boolean,
    furnaceItemCount: Int,
    isolatedCount: Int,
    hasGuide: Boolean,
    onOpenSettings: () -> Unit,
    onOpenProcess: () -> Unit,
    onOpenFreeBlend: () -> Unit,
    onOpenRecovery: () -> Unit,
    onOpenGuide: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp)
                .padding(bottom = 16.dp),
        ) {
            ForgeSheetMenuRow(
                label = stringResource(R.string.distill_settings_title),
                first = true,
                onClick = onOpenSettings,
            )
            if (hasSteps) {
                ForgeSheetMenuRow(
                    label = stringResource(R.string.forge_shell_more_process),
                    first = false,
                    onClick = onOpenProcess,
                )
            }
            if (furnaceItemCount > 0) {
                ForgeSheetMenuRow(
                    label = stringResource(R.string.forge_shell_free_blend_count, furnaceItemCount),
                    first = false,
                    onClick = onOpenFreeBlend,
                )
            }
            if (isolatedCount > 0) {
                ForgeSheetMenuRow(
                    label = stringResource(R.string.forge_shell_recovery_title),
                    first = false,
                    onClick = onOpenRecovery,
                )
            }
            if (hasGuide) {
                ForgeSheetMenuRow(
                    label = stringResource(R.string.forge_shell_more_guide),
                    first = false,
                    onClick = onOpenGuide,
                )
            }
        }
    }
}

@Composable
private fun ForgeSheetMenuRow(
    label: String,
    first: Boolean,
    trailing: String? = null,
    onClick: () -> Unit,
) {
    if (!first) {
        HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 46.dp)
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (!trailing.isNullOrBlank()) {
            Text(
                text = trailing,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ---- Sheet: Models ----

@Composable
private fun ForgeModelsSheet(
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
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 14.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.forge_shell_models_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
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
                    inlineInSheet = true,
                )

                if (showWriter) {
                    HorizontalDivider(thickness = 0.65.dp)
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
                        inlineInSheet = true,
                    )
                }

                if (showReviewer) {
                    HorizontalDivider(thickness = 0.65.dp)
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
                        inlineInSheet = true,
                    )
                }
            }
        }
    }
}

// ---- Sheet: Pre-Run Preview ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgePreviewSheet(
    state: ForgePreviewDialogState,
    draft: ForgeDraft,
    steps: List<ForgeStep>,
    onSwitchAction: (ForgeAction) -> Unit,
    onConfirmRun: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    val taskTitleById = remember(draft.tasks) {
        draft.tasks.associate { it.id to it.title.ifBlank { it.prompt.take(24) } }
    }
    val itemTitleById = remember(steps) {
        buildMap<String, String> {
            steps.forEach { s ->
                s.output?.items.orEmpty().forEach { item ->
                    if (item.title.isNotBlank()) put(item.id, item.title)
                }
            }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 14.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val actionLabel = if (state.command.action.isNotBlank()) {
                "${stringResource(R.string.forge_shell_preview_title)} · ${stringResource(forgeStepKindLabelRes(state.command.action))}"
            } else {
                stringResource(R.string.forge_shell_preview_title)
            }
            Text(
                text = actionLabel,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            if (state.availableActions.size > 1) {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        state.availableActions.forEach { candidate ->
                            CliChoiceChip(
                                label = candidate.label,
                                selected = candidate.command.action == state.command.action,
                                onClick = { onSwitchAction(candidate) },
                            )
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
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
                        val pres = ForgePresentation.errorPresentation(state.errorCode)
                        Text(
                            text = stringResource(pres.titleRes),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            text = stringResource(pres.reasonRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                                shape = RoundedCornerShape(8.dp),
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
                                    preview.pending.forEach { rawItem ->
                                        // Resolve IDs to readable task/item titles instead of echoing raw IDs.
                                        val display = itemTitleById[rawItem] ?: taskTitleById[rawItem] ?: rawItem
                                        Text(
                                            text = "• $display",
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
                                val qLabel = taskTitleById[input.questionId]
                                    ?: input.questionId.takeIf { it.isNotBlank() && it.length <= 24 }
                                    ?: "#${idx + 1}"
                                ForgePreviewInputCard(index = idx + 1, label = qLabel, input = input)
                            }
                        }
                    }
                }
            }

            if (state.preview != null && !state.loading) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.heightIn(min = 40.dp),
                    ) {
                        Text(stringResource(R.string.forge_shell_close))
                    }
                    Button(
                        onClick = onConfirmRun,
                        enabled = state.preview.count > 0 || state.preview.reusable > 0,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 40.dp)
                            .testTag("forge_shell_preview_confirm_run"),
                    ) {
                        Text(stringResource(R.string.forge_shell_preview_run_btn))
                    }
                }
            }
        }
    }
}

@Composable
private fun ForgePreviewInputCard(
    index: Int,
    label: String,
    input: DistillTrialInput,
) {
    var expanded by remember(index, input.questionId) { mutableStateOf(index == 1) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 38.dp)
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.forge_shell_preview_input_item, index, label),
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
                        Text(text = input.system, style = MaterialTheme.typography.bodySmall)
                    }
                    if (input.user.isNotBlank()) {
                        Text(
                            text = stringResource(R.string.forge_shell_preview_user),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(text = input.user, style = MaterialTheme.typography.bodySmall)
                    }
                    if (input.messages.isNotEmpty() && input.system.isBlank() && input.user.isBlank()) {
                        Text(
                            text = stringResource(R.string.forge_shell_preview_messages, input.messages.size),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        input.messages.forEach { msg ->
                            Text(text = "[${msg.role}] ${msg.text}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

// ---- Sheet: Process / Step Inspector ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeStepsInspectorSheet(
    buffer: ForgeMethodBuffer,
    busy: Boolean,
    onSelectStep: (String?) -> Unit,
    onLoadMoreText: (String) -> Unit,
    onCopyText: (String) -> Unit,
    onRetryRun: (runId: String, stepIds: List<String>, nonStream: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val steps = buffer.mergedSteps
    val groupedRuns = remember(steps) {
        val map = LinkedHashMap<String, MutableList<ForgeStep>>()
        for (step in steps) {
            map.getOrPut(step.runId) { mutableListOf() }.add(step)
        }
        map.entries.toList().reversed()
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.forge_shell_rounds),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            if (steps.isEmpty()) {
                Text(
                    text = stringResource(R.string.forge_shell_steps_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    groupedRuns.forEachIndexed { runIdx, (runId, runSteps) ->
                        ForgeRunGroupSection(
                            runOrdinal = groupedRuns.size - runIdx,
                            runId = runId,
                            runSteps = runSteps,
                            buffer = buffer,
                            busy = busy,
                            onSelectStep = onSelectStep,
                            onLoadMoreText = onLoadMoreText,
                            onCopyText = onCopyText,
                            onRetryRun = onRetryRun,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeRunGroupSection(
    runOrdinal: Int,
    runId: String,
    runSteps: List<ForgeStep>,
    buffer: ForgeMethodBuffer,
    busy: Boolean,
    onSelectStep: (String?) -> Unit,
    onLoadMoreText: (String) -> Unit,
    onCopyText: (String) -> Unit,
    onRetryRun: (runId: String, stepIds: List<String>, nonStream: Boolean) -> Unit,
) {
    val latestIdByUnit = remember(runSteps) {
        runSteps.groupBy { it.unitKey }.mapValues { (_, list) -> list.maxBy { it.attempt }.id }
    }
    val latestUnitSteps = remember(runSteps, latestIdByUnit) {
        runSteps.filter { latestIdByUnit[it.unitKey] == it.id }
    }
    val retryableFailed = latestUnitSteps.filter { it.status == "failed" || it.status == "stopped" }
    val retryablePartial = latestUnitSteps.filter { it.status == "partial" && it.effectiveAssessment().incomplete }
    val retryableUnconfirmed = latestUnitSteps.filter { it.status == "unconfirmed" }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.forge_shell_run_group_title, "#$runOrdinal", runSteps.size),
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
            if (!busy && retryablePartial.isNotEmpty()) {
                TextButton(
                    onClick = { onRetryRun(runId, retryablePartial.map { it.id }, false) },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(stringResource(R.string.forge_shell_retry_partial), style = MaterialTheme.typography.labelSmall)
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
            ForgeStepInspectorItem(
                step = step,
                runId = runId,
                expanded = buffer.selectedStepId == step.id,
                isLatestForUnit = latestIdByUnit[step.unitKey] == step.id,
                isLoadingMore = step.id in buffer.loadingStepIds,
                liveTailText = buffer.liveTail?.takeIf { it.stepId == step.id }?.text,
                busy = busy,
                onToggleExpand = { onSelectStep(if (buffer.selectedStepId == step.id) null else step.id) },
                onLoadMoreText = { onLoadMoreText(step.id) },
                onCopyText = onCopyText,
                onRetry = { nonStream -> onRetryRun(runId, listOf(step.id), nonStream) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeStepInspectorItem(
    step: ForgeStep,
    runId: String,
    expanded: Boolean,
    isLatestForUnit: Boolean,
    isLoadingMore: Boolean,
    liveTailText: String?,
    busy: Boolean,
    onToggleExpand: () -> Unit,
    onLoadMoreText: () -> Unit,
    onCopyText: (String) -> Unit,
    onRetry: (nonStream: Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = colors.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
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
                    color = colors.onSurfaceVariant,
                )
                step.model?.modelName?.takeIf { it.isNotBlank() }?.let { modelName ->
                    Text(
                        text = "· $modelName",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }

            if (!step.errorCode.isNullOrBlank()) {
                val pres = ForgePresentation.errorPresentation(
                    code = step.errorCode,
                    httpStatus = step.errorHttpStatus,
                    canRetryNonStream = step.canRetryNonStream,
                )
                Text(
                    text = stringResource(pres.titleRes),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = colors.error,
                )
                if (expanded) {
                    Text(
                        text = stringResource(pres.reasonRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }

            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TextButton(
                        onClick = onToggleExpand,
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
                    if (!busy && step.isRetryableStatus() && isLatestForUnit) {
                        TextButton(
                            onClick = { onRetry(false) },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(stringResource(R.string.forge_shell_retry_unit), style = MaterialTheme.typography.labelSmall)
                        }
                        if (step.canRetryNonStream || step.status == "failed" || step.status == "unconfirmed") {
                            TextButton(
                                onClick = { onRetry(true) },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(stringResource(R.string.forge_shell_retry_non_stream), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }

            if (expanded) {
                HorizontalDivider(thickness = 0.65.dp)
                if (step.status == "running") {
                    // Display plain-text live tail window (max 2048 UTF-16 units), never Markdown.
                    Text(
                        text = stringResource(R.string.forge_shell_live_tail_title),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.primary,
                    )
                    Text(
                        text = liveTailText?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.forge_shell_live_tail_waiting),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurface,
                    )
                } else {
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
                                color = colors.onSurfaceVariant,
                            )
                        }
                        if (output.warnings.isNotEmpty()) {
                            val warningLabels = output.warnings.map { ForgePresentation.warningRes(it) }.distinct()
                            Text(
                                text = stringResource(R.string.forge_shell_step_warnings),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.tertiary,
                            )
                            warningLabels.forEach { res ->
                                Text("• ${stringResource(res)}", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        val textToShow = output.text.ifBlank { output.style?.rendered.orEmpty() }
                        if (textToShow.isNotBlank()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = stringResource(R.string.forge_shell_step_raw_output),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.primary,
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
                                Text(text = textToShow, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        if (step.total > step.end && step.end > 0) {
                            OutlinedButton(
                                onClick = onLoadMoreText,
                                enabled = !isLoadingMore,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.forge_shell_step_load_more, step.end, step.total),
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

// ---- Sheet: Unconfirmed Retry Confirmation ----

@Composable
private fun ForgeUnconfirmedRetrySheet(
    state: ForgeRetryConfirmState,
    draft: ForgeDraft,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val taskTitleById = remember(draft.tasks) {
        draft.tasks.associate { it.id to it.title.ifBlank { it.prompt.take(24) } }
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.forge_shell_unconfirmed_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(R.string.forge_shell_unconfirmed_desc, state.unconfirmedSteps.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.command.nonStream) {
                Text(
                    text = stringResource(R.string.forge_shell_unconfirmed_non_stream_note),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                state.unconfirmedSteps.forEach { step ->
                    val taskLabel = step.taskId?.let { taskTitleById[it] }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "${stringResource(forgeStepKindLabelRes(step.kind))} · ${stringResource(R.string.forge_shell_step_attempt, step.attempt)}",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (!taskLabel.isNullOrBlank()) {
                                Text(
                                    text = taskLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 40.dp),
                ) {
                    Text(stringResource(R.string.forge_shell_cancel))
                }
                Button(
                    onClick = onConfirm,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 40.dp)
                        .testTag("forge_shell_unconfirmed_confirm_btn"),
                ) {
                    Text(stringResource(R.string.forge_shell_unconfirmed_confirm))
                }
            }
        }
    }
}

// ---- Sheet: Draft Conflict Resolution ----

@Composable
private fun ForgeDraftConflictSheet(
    conflict: ForgeDraftConflict,
    onKeepMine: () -> Unit,
    onUseRemote: () -> Unit,
    onSaveAsNew: () -> Unit,
    onContinueEditing: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    ModalBottomSheet(onDismissRequest = onContinueEditing, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.forge_shell_conflict_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.forge_shell_conflict_banner),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ForgeDraftSnapshotCard(
                    heading = stringResource(R.string.forge_shell_conflict_local),
                    draft = conflict.localDraft,
                )
                ForgeDraftSnapshotCard(
                    heading = stringResource(R.string.forge_shell_conflict_remote),
                    draft = conflict.remoteSession.draft,
                )
            }
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Button(
                    onClick = onKeepMine,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .testTag("forge_conflict_keep_mine"),
                ) {
                    Text(stringResource(R.string.forge_shell_conflict_keep_mine))
                }
                OutlinedButton(
                    onClick = onUseRemote,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .testTag("forge_conflict_use_remote"),
                ) {
                    Text(stringResource(R.string.forge_shell_conflict_use_remote))
                }
                OutlinedButton(
                    onClick = onSaveAsNew,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .testTag("forge_conflict_save_new"),
                ) {
                    Text(stringResource(R.string.forge_shell_conflict_save_new))
                }
            }
        }
    }
}

@Composable
private fun ForgeDraftSnapshotCard(heading: String, draft: ForgeDraft) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        SelectionContainer {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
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

// ---- Sheet: History & Trash ----

private enum class ForgeHistoryTab { ALL, METHOD, TRASH }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeHistorySheet(
    currentMethod: String,
    activeSessionId: String?,
    summaries: List<ForgeSummary>,
    trashSummaries: List<ForgeSummary>,
    sessionStatuses: Map<String, String>,
    loadingTrash: Boolean,
    onSelectSession: (ForgeSummary) -> Unit,
    onNewSession: () -> Unit,
    onDiscardSession: (String) -> Unit,
    onRestoreSession: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var tab by remember { mutableStateOf(ForgeHistoryTab.ALL) }
    val filtered = remember(tab, currentMethod, summaries, trashSummaries) {
        when (tab) {
            ForgeHistoryTab.ALL -> summaries.filter { it.deletedAt == null }
            ForgeHistoryTab.METHOD -> summaries.filter { it.method == currentMethod && it.deletedAt == null }
            ForgeHistoryTab.TRASH -> trashSummaries
        }
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.forge_shell_history_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                TextButton(
                    onClick = onNewSession,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Icon(HugeIcons.Add01, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(3.dp))
                    Text(stringResource(R.string.forge_shell_new_session), style = MaterialTheme.typography.labelMedium)
                }
            }

            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CliChoiceChip(
                        label = stringResource(R.string.forge_shell_history_tab_all),
                        selected = tab == ForgeHistoryTab.ALL,
                        onClick = { tab = ForgeHistoryTab.ALL },
                    )
                    CliChoiceChip(
                        label = forgeMethodName(currentMethod),
                        selected = tab == ForgeHistoryTab.METHOD,
                        onClick = { tab = ForgeHistoryTab.METHOD },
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
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                ) {
                    filtered.forEachIndexed { idx, item ->
                        if (idx > 0) {
                            HorizontalDivider(
                                thickness = 0.65.dp,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
                            )
                        }
                        val status = if (item.activeRunId != null) "running" else sessionStatuses[item.id] ?: "draft"
                        ForgeHistoryRowItem(
                            context = context,
                            item = item,
                            isCurrent = item.id == activeSessionId,
                            status = status,
                            isTrash = tab == ForgeHistoryTab.TRASH,
                            onClick = { onSelectSession(item) },
                            onDiscard = { onDiscardSession(item.id) },
                            onRestore = { onRestoreSession(item.id) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ForgeHistoryRowItem(
    context: Context,
    item: ForgeSummary,
    isCurrent: Boolean,
    status: String,
    isTrash: Boolean,
    onClick: () -> Unit,
    onDiscard: (() -> Unit)?,
    onRestore: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val methodTitle = forgeMethodName(item.method)
    val timeLabel = remember(item.updatedAt) { formatForgeUpdatedAt(context, item.updatedAt) }
    val statusLabel = stringResource(forgeHistoryStatusLabelRes(status))
    val isErrorStatus = status == "failed" || status == "unconfirmed"
    val subLine = listOfNotNull(
        methodTitle,
        timeLabel.takeIf { it.isNotBlank() },
        statusLabel,
    ).joinToString(" · ")

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 54.dp)
            .clickable(enabled = !isTrash, onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = item.title.ifBlank {
                        stringResource(R.string.forge_shell_untitled_session, methodTitle)
                    },
                    style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 22.sp),
                    fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isCurrent) {
                    Text(
                        text = stringResource(R.string.forge_shell_history_current),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.primary,
                    )
                }
            }
            Text(
                text = subLine,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp),
                color = if (isErrorStatus) colors.error else colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (isTrash && onRestore != null) {
            TextButton(
                onClick = onRestore,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Text(stringResource(R.string.forge_shell_history_restore), style = MaterialTheme.typography.labelMedium)
            }
        } else if (!isTrash && onDiscard != null) {
            IconButton(
                onClick = onDiscard,
                modifier = Modifier.size(32.dp),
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

private fun formatForgeUpdatedAt(context: Context, updatedAt: Long): String {
    if (updatedAt <= 0L) return ""
    val diffMs = (System.currentTimeMillis() - updatedAt).coerceAtLeast(0L)
    val diffMin = diffMs / 60_000L
    return when {
        diffMin < 1L -> context.getString(R.string.forge_shell_history_just_now)
        diffMin < 60L -> context.getString(R.string.forge_shell_history_minutes_ago, diffMin.toInt())
        else -> DateUtils.formatDateTime(
            context,
            updatedAt,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
        )
    }
}

private fun forgeHistoryStatusLabelRes(status: String): Int = when (status) {
    "queued" -> R.string.forge_shell_history_status_queued
    "running", "stopping" -> R.string.forge_shell_history_running
    "done" -> R.string.forge_shell_history_status_done
    "partial" -> R.string.forge_shell_history_status_partial
    "failed" -> R.string.forge_shell_history_status_failed
    "stopped" -> R.string.forge_shell_history_status_stopped
    "unconfirmed" -> R.string.forge_shell_history_status_unconfirmed
    else -> R.string.forge_shell_history_status_draft
}

// ---- Sheet: Incoming Material Placement ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeIncomingMaterialSheet(
    state: ForgeIncomingPlacementState,
    targetHasExisting: Boolean,
    onTargetMethodChange: (String) -> Unit,
    onStartNew: () -> Unit,
    onAppendCurrent: () -> Unit,
    onReplacePrimary: () -> Unit,
    onReplaceSingle: () -> Unit,
    onDismiss: () -> Unit,
) {
    val targetMethodName = forgeMethodName(state.targetMethod)
    val materialLabel = state.material.label.ifBlank { state.material.source.name }
    val supportsMultiple = state.targetMethod in FORGE_MULTI_SOURCE_METHODS
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.forge_shell_incoming_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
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
                    text = stringResource(R.string.forge_shell_incoming_existing_note, targetMethodName, materialLabel),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Button(
                onClick = onStartNew,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 40.dp)
                    .testTag("forge_incoming_new_btn"),
            ) {
                Text(stringResource(R.string.forge_shell_incoming_new_session))
            }
            if (targetHasExisting) {
                if (supportsMultiple) {
                    OutlinedButton(
                        onClick = onAppendCurrent,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 40.dp)
                            .testTag("forge_incoming_append_btn"),
                    ) {
                        Text(stringResource(R.string.forge_shell_incoming_append))
                    }
                    OutlinedButton(
                        onClick = onReplacePrimary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 40.dp)
                            .testTag("forge_incoming_primary_btn"),
                    ) {
                        Text(stringResource(R.string.forge_shell_incoming_replace_primary))
                    }
                } else {
                    OutlinedButton(
                        onClick = onReplaceSingle,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 40.dp)
                            .testTag("forge_incoming_replace_btn"),
                    ) {
                        Text(stringResource(R.string.forge_shell_incoming_replace_single))
                    }
                }
            }
        }
    }
}

// ---- Sheet: Compare -> Blend Transfer Placement ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeTransferPlacementSheet(
    state: ForgeTransferPlacementState,
    styles: List<DistillStyleSummary>,
    onSelectPrimary: (ForgeSource?) -> Unit,
    onConfirm: (appendToExisting: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val blendName = forgeMethodName("blend")
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.forge_shell_incoming_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )

            // Show or allow picking primary style for a new blend session.
            val selectedPrimary = state.selectedPrimary
            if (selectedPrimary != null) {
                val primaryName = selectedPrimary.name.ifBlank {
                    styles.firstOrNull { it.id == selectedPrimary.styleId }?.name?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.forge_work_unnamed_style)
                }
                Text(
                    text = "${stringResource(R.string.forge_work_primary_badge)} · $primaryName",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (styles.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.forge_shell_hint_blend_primary),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        styles.forEach { st ->
                            CliChoiceChip(
                                label = st.name.ifBlank { stringResource(R.string.forge_work_unnamed_style) },
                                selected = state.selectedPrimary?.styleId == st.id,
                                onClick = {
                                    onSelectPrimary(
                                        ForgeSource(
                                            styleId = st.id,
                                            revision = st.revision,
                                            kind = "style",
                                            name = st.name,
                                        ),
                                    )
                                },
                            )
                        }
                    }
                }
            }

            Button(
                onClick = { onConfirm(false) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 40.dp)
                    .testTag("forge_transfer_new_btn"),
            ) {
                Text(stringResource(R.string.forge_shell_incoming_new_session))
            }

            if (state.targetBlend != null) {
                val targetLabel = state.targetBlend.title.ifBlank {
                    stringResource(R.string.forge_shell_untitled_session, blendName)
                }
                Text(
                    text = stringResource(R.string.forge_shell_incoming_existing_note, blendName, targetLabel),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { onConfirm(true) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .testTag("forge_transfer_append_btn"),
                ) {
                    Text(stringResource(R.string.forge_shell_incoming_append))
                }
            }
        }
    }
}

// ---- Sheet: Pre-Restore Isolated Work Copies ----

@Composable
private fun ForgeRecoverySheet(
    copies: List<ForgeRecordCopy>,
    onCopyText: (String) -> Unit,
    onOpenAsNew: (ForgeRecordCopy) -> Unit,
    onDelete: (ForgeRecordCopy) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.forge_shell_recovery_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(R.string.forge_shell_recovery_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                copies.forEach { copy ->
                    val draft = copy.pendingDraft ?: copy.baseDraft ?: ForgeDraft()
                    val snippet = buildString {
                        listOf(draft.title, draft.intent, draft.direction, draft.keep, draft.feedback)
                            .filter { it.isNotBlank() }
                            .forEach { appendLine(it) }
                        copy.byStep.values.forEach { wc ->
                            wc.editsByBlock.values.forEach { appendLine(it) }
                        }
                    }.trim()

                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = forgeMethodName(copy.method),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (snippet.isNotBlank()) {
                                SelectionContainer {
                                    Text(
                                        text = snippet,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 6,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (snippet.isNotBlank()) {
                                    TextButton(
                                        onClick = { onCopyText(snippet) },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                    ) {
                                        Text(stringResource(R.string.forge_shell_step_copy))
                                    }
                                }
                                TextButton(
                                    onClick = { onOpenAsNew(copy) },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    Text(stringResource(R.string.forge_shell_recovery_copy_to_new))
                                }
                                TextButton(
                                    onClick = { onDelete(copy) },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.forge_shell_recovery_delete),
                                        color = MaterialTheme.colorScheme.error,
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

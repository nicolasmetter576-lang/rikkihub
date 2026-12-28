package me.rerere.rikkihub.ui.pages.assistant.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material3.OutlinedTextField
import kotlinx.coroutines.launch
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillBlockPatch
import me.rerere.rikkihub.data.distill.DistillBlockPatchAction
import me.rerere.rikkihub.data.distill.DistillFieldChange
import me.rerere.rikkihub.data.distill.DistillFormatRenderer
import me.rerere.rikkihub.data.distill.DistillHeadingBodySpacing
import me.rerere.rikkihub.data.distill.DistillOutputFormat
import me.rerere.rikkihub.data.distill.DistillRepository
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.data.distill.DistillStyleUpdateRequest
import me.rerere.rikkihub.data.distill.DistillStyleUpdateResult
import kotlin.uuid.Uuid
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkihub.data.ai.transformers.TransformerContext
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.newRegexScript
import me.rerere.rikkihub.data.model.regexScripts
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.data.model.withRegexScripts
import me.rerere.rikkihub.ui.components.message.ChatMessage
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.prompt.RegexScriptCard
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ai.TavernScriptSettings
import me.rerere.rikkihub.ui.components.ui.CommitOnDoneTextField
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.Select
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.ChatFontProvider
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.ui.theme.JetbrainsMono
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.utils.UiState
import me.rerere.rikkihub.utils.onError
import me.rerere.rikkihub.utils.onSuccess
import me.rerere.tavern.prompt.PromptEntry
import me.rerere.tavern.regex.RegexScript
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import sh.calvin.reorderable.ReorderableColumn

@Composable
fun AssistantPromptPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(parameters = { parametersOf(id) })
    val navController = LocalNavController.current
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val retainedConflicts by vm.promptDraftConflicts.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            AppTopBar(
                title = { Text(stringResource(R.string.assistant_page_tab_prompt)) },
                navigationIcon = { BackButton() },
                actions = {
                    TextButton(
                        onClick = {
                            vm.commitPendingPromptDrafts()
                            navController.navigate(Screen.Distill(targetAssistantId = id))
                        },
                        modifier = Modifier.testTag("assistant_prompt_add_from_library"),
                    ) {
                        Icon(HugeIcons.BookOpen01, null, Modifier.size(16.dp))
                        Text(
                            text = stringResource(R.string.distill_add_from_library),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { innerPadding ->
        // 等真实助手到达后再按预设选择初始标签，跳过 VM 的占位助手。
        if (assistant.id.toString().equals(id, ignoreCase = true)) {
            key(id) {
                AssistantPromptContent(
                    vm = vm,
                    assistant = assistant,
                    settings = settings,
                    retainedConflicts = retainedConflicts,
                    modifier = Modifier.fillMaxSize().padding(innerPadding).imePadding(),
                )
            }
        }
    }
}

private enum class PromptTab(val label: Int) {
    LIST(R.string.prompt_layout_list),
    MERGED(R.string.prompt_layout_merged),
    PREVIEW(R.string.prompt_tpl_entry_preview),
}

@Composable
private fun AssistantPromptContent(
    vm: AssistantDetailVM,
    assistant: Assistant,
    settings: Settings,
    retainedConflicts: List<PromptDraftConflict>,
    modifier: Modifier,
) {
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val onUpdate: ((Assistant) -> Assistant) -> Unit = vm::updatePrompt
    val model = remember(settings.providers, assistant.chatModelId, settings.chatModelId) {
        settings.findModelById(assistant.chatModelId, settings.chatModelId)
    }
    val drafts = vm.promptDrafts
    val visible = remember(assistant.promptPreset, assistant.tavernMode) { assistant.visiblePromptEntries() }
    LaunchedEffect(assistant) { drafts.sync(assistant) }
    val entries = drafts.overlay(visible)
    val merged = assistant.mergedSheetEntries(entries)
    val preview = assistant.needsPromptPreview(entries)
    val count = entries.sumOf { if (it.enabled && it.marker != true) it.content.orEmpty().length else 0 }
    var tab by rememberSaveable { mutableStateOf(if (merged.isEmpty()) PromptTab.LIST else PromptTab.MERGED) }
    var singleId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var advancedId by rememberSaveable { mutableStateOf<String?>(null) }
    var conflictDialogOpen by rememberSaveable { mutableStateOf(false) }
    var requestedId by remember { mutableStateOf<String?>(null) }
    var focusId by remember { mutableStateOf<String?>(null) }
    val single = entries.firstOrNull { it.identifier == singleId && it.marker != true }
    val activeConflicts = remember(drafts.conflicts, retainedConflicts) {
        val byId = LinkedHashMap<String, PromptDraftConflict>()
        retainedConflicts.forEach { byId[it.entryId] = it }
        drafts.conflicts.forEach { byId[it.entryId] = it }
        byId.values.toList()
    }
    val conflictEntryIds = remember(activeConflicts) { activeConflicts.mapTo(HashSet()) { it.entryId } }
    val failedEntryIds = drafts.failedEntryIds

    LaunchedEffect(vm) {
        vm.promptWriteReceipts.collect { receipt ->
            when (receipt) {
                is PromptWriteReceipt.Committed -> Unit
                is PromptWriteReceipt.Conflict -> {
                    val isLinked = receipt.conflict.linkedSource != null
                    toaster.show(
                        message = context.getString(receipt.titleRes),
                        type = if (isLinked) ToastType.Info else ToastType.Warning,
                        action = ToastAction(
                            context.getString(
                                if (isLinked) R.string.distill_prompt_linked_save_action
                                else R.string.distill_prompt_conflict_review,
                            ),
                        ) {
                            conflictDialogOpen = true
                        },
                    )
                }
                is PromptWriteReceipt.CopySaved -> {
                    toaster.show(
                        message = context.getString(receipt.noticeRes),
                        type = ToastType.Info,
                    )
                }
                is PromptWriteReceipt.Failed -> {
                    toaster.show(
                        message = context.getString(receipt.messageRes),
                        type = ToastType.Error,
                        action = ToastAction(context.getString(R.string.distill_retry)) {
                            vm.retryPromptSave(receipt.entryId)
                        },
                    )
                }
            }
        }
    }
    LaunchedEffect(activeConflicts.isEmpty()) {
        if (activeConflicts.isEmpty()) conflictDialogOpen = false
    }
    LaunchedEffect(preview) {
        if (!preview && tab == PromptTab.PREVIEW) tab = PromptTab.MERGED
    }

    BoxWithConstraints(modifier) {
        val wide = maxWidth >= 640.dp
        // 新增条目也按回传后的实际位置打开，聊天历史可能已被移到新增位置之前。
        val requested = entries.firstOrNull { it.identifier == requestedId }
        LaunchedEffect(requested?.identifier) {
            if (requested != null) {
                val id = requested.identifier
                selectedId = id
                if (wide && requested in merged) {
                    tab = PromptTab.MERGED
                    singleId = null
                    focusId = id
                } else {
                    singleId = id
                    focusId = null
                }
                requestedId = null
            }
        }
        val current = when {
            wide && tab == PromptTab.LIST -> PromptTab.MERGED
            !preview && tab == PromptTab.PREVIEW -> PromptTab.MERGED
            else -> tab
        }
        val listScroll = rememberScrollState()
        val mergedScroll = rememberScrollState()
        val previewScroll = rememberScrollState()
        val scroll = when (current) {
            PromptTab.LIST -> listScroll
            PromptTab.MERGED -> mergedScroll
            PromptTab.PREVIEW -> previewScroll
        }
        val list: @Composable () -> Unit = {
            PromptLayoutEditor(
                assistant = assistant,
                entries = entries,
                modelContextLength = model?.contextLength?.takeIf { it > 0 },
                wide = wide,
                selectedId = if (wide) single?.identifier ?: selectedId else null,
                onEdit = { requestedId = it },
                onAdvanced = { advancedId = it },
                onUpdate = onUpdate,
                onAddFromDistill = {
                    vm.commitPendingPromptDrafts()
                    navController.navigate(Screen.Distill(targetAssistantId = assistant.id.toString()))
                },
                conflictEntryIds = conflictEntryIds,
            )
        }
        Row(Modifier.fillMaxSize()) {
            if (wide) {
                Column(
                    Modifier.width(288.dp).fillMaxHeight().verticalScroll(listScroll)
                        .padding(start = 10.dp, end = 10.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    list()
                    PromptSettings(assistant, settings, model, onUpdate)
                }
                VerticalDivider()
            }

            Column(Modifier.weight(1f).fillMaxHeight().padding(horizontal = AppSpacing.sm)) {
                PromptToolbar(
                    wide, current, preview, single.takeIf { wide }, count,
                    onSelect = {
                        singleId = null
                        tab = it
                    },
                )
                if (activeConflicts.isNotEmpty()) {
                    PromptConflictBanner(
                        count = activeConflicts.size,
                        linked = activeConflicts.all { it.linkedSource != null },
                        onReview = { conflictDialogOpen = true },
                    )
                }
                if (failedEntryIds.isNotEmpty()) {
                    PromptSaveFailedBanner(
                        onRetryAll = { failedEntryIds.forEach(vm::retryPromptSave) },
                    )
                }
                if (wide && single != null) {
                    SinglePromptEditor(
                        single, drafts, wide = true,
                        onAdvanced = { advancedId = single.identifier },
                        onUpdate = onUpdate,
                        modifier = Modifier.fillMaxSize().padding(bottom = AppSpacing.sm),
                    )
                } else if (wide && current == PromptTab.MERGED) {
                    SeamlessMergedPromptEditor(
                        merged, drafts, focusId,
                        onFocused = { selectedId = it },
                        onFocusHandled = { focusId = null },
                        modifier = Modifier.fillMaxSize().padding(bottom = AppSpacing.sm),
                    )
                } else {
                    Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(scroll).padding(bottom = AppSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        when (current) {
                            PromptTab.LIST -> list()
                            PromptTab.MERGED -> SeamlessMergedPromptEditor(
                                merged, drafts, null, onFocused = { selectedId = it }, modifier = Modifier.fillMaxWidth(),
                            )
                            PromptTab.PREVIEW -> PromptPreview(assistant, entries, settings, model)
                        }
                        if (!wide && current != PromptTab.PREVIEW) PromptSettings(assistant, settings, model, onUpdate)
                    }
                }
            }
        }
        if (!wide && single != null) {
            PromptEditSheet(
                single, entries, drafts,
                onSelect = { singleId = it },
                onAdvanced = { advancedId = single.identifier },
                onDismiss = { singleId = null },
                onUpdate = onUpdate,
            )
        }
        PromptEntryDialogs(
            assistant = assistant,
            entries = entries,
            advancedId = advancedId,
            onDismiss = { advancedId = null },
            onUpdate = onUpdate,
            onRemoveEntry = vm::removePromptEntry,
            onSetEntryLiteral = vm::setPromptEntryLiteral,
        )
        if (conflictDialogOpen && activeConflicts.isNotEmpty()) {
            PromptDraftConflictSheet(
                conflicts = activeConflicts,
                onKeepMine = vm::resolvePromptConflictKeepMine,
                onKeepLatest = vm::resolvePromptConflictKeepLatest,
                onSaveCopy = { vm.resolvePromptConflictSaveCopy(it) },
                onDismiss = { conflictDialogOpen = false },
            )
        }
    }
}

@Composable
private fun PromptConflictBanner(
    count: Int,
    linked: Boolean,
    onReview: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val containerColor = if (linked) colors.secondaryContainer.copy(alpha = 0.72f)
    else colors.errorContainer.copy(alpha = 0.65f)
    val contentColor = if (linked) colors.onSecondaryContainer else colors.onErrorContainer
    Surface(
        onClick = onReview,
        shape = MaterialTheme.shapes.small,
        color = containerColor,
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .testTag("prompt_draft_conflict_banner"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (linked) HugeIcons.BookOpen01 else HugeIcons.Alert02,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = if (linked) colors.primary else colors.error,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(if (linked) R.string.distill_follow_review else R.string.distill_conflict_title) + if (count > 1) " ($count)" else "",
                    style = MaterialTheme.typography.labelLarge,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(if (linked) R.string.distill_follow_review_hint else R.string.distill_conflict_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(onClick = onReview) {
                Text(
                    stringResource(
                        if (linked) R.string.distill_prompt_linked_save_action
                        else R.string.distill_prompt_conflict_review,
                    ),
                )
            }
        }
    }
}

@Composable
private fun PromptSaveFailedBanner(
    onRetryAll: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.small,
        color = colors.tertiaryContainer.copy(alpha = 0.65f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .testTag("prompt_draft_save_failed_banner"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_save_failed),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onTertiaryContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onRetryAll) {
                Text(stringResource(R.string.distill_retry))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PromptDraftConflictSheet(
    conflicts: List<PromptDraftConflict>,
    onKeepMine: (String) -> Unit,
    onKeepLatest: (String) -> Unit,
    onSaveCopy: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val colors = MaterialTheme.colorScheme
    val linked = conflicts.all { it.linkedSource != null }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = AppSpacing.md, end = AppSpacing.md, bottom = AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(if (linked) R.string.distill_follow_review else R.string.distill_conflict_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(if (linked) R.string.distill_follow_review_hint else R.string.distill_conflict_desc),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            conflicts.forEach { conflict ->
                key(conflict.entryId) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("prompt_conflict_card_${conflict.entryId}"),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = conflict.entryName.ifBlank { stringResource(R.string.distill_candidate_unnamed_block) },
                                style = MaterialTheme.typography.titleSmall,
                            )
                            if (conflict.entryMissing) {
                                Text(
                                    text = stringResource(R.string.distill_prompt_conflict_removed),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.error,
                                )
                            } else {
                                if (conflict.baselineContent.isNotEmpty() &&
                                    conflict.baselineContent != conflict.latestContent &&
                                    conflict.baselineContent != conflict.draftContent
                                ) {
                                    PromptConflictTextBox(
                                        label = stringResource(R.string.distill_merge_compare_last),
                                        text = conflict.baselineContent,
                                        highlighted = false,
                                    )
                                }
                                if (conflict.latestContent != null) {
                                    PromptConflictTextBox(
                                        label = stringResource(R.string.distill_prompt_compare_original),
                                        text = conflict.latestContent,
                                        highlighted = false,
                                    )
                                }
                            }
                            PromptConflictTextBox(
                                label = stringResource(R.string.distill_prompt_compare_mine),
                                text = conflict.draftContent,
                                highlighted = true,
                            )
                            if (conflict.linkedSource != null) {
                                LinkedSourceEditor(conflict) { onKeepLatest(conflict.entryId) }
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (conflict.entryMissing) {
                                    Button(onClick = { onSaveCopy(conflict.entryId) }) {
                                        Text(stringResource(R.string.distill_prompt_conflict_restore_entry))
                                    }
                                    OutlinedButton(onClick = { onKeepLatest(conflict.entryId) }) {
                                        Text(stringResource(R.string.distill_prompt_conflict_discard))
                                    }
                                } else {
                                    Button(onClick = { onKeepMine(conflict.entryId) }) {
                                        Text(stringResource(
                                            if (conflict.linkedSource != null) R.string.distill_follow_local_edit
                                            else R.string.distill_conflict_keep_mine,
                                        ))
                                    }
                                    OutlinedButton(onClick = { onKeepLatest(conflict.entryId) }) {
                                        Text(stringResource(R.string.distill_conflict_keep_latest))
                                    }
                                    OutlinedButton(onClick = { onSaveCopy(conflict.entryId) }) {
                                        Text(stringResource(R.string.distill_conflict_save_copy))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.distill_close))
                }
            }
        }
    }
}

private data class LinkedSourceUnwrapResult(
    val prefill: String,
    val ambiguous: Boolean,
)

/**
 * Losslessly strips automatic heading wrappers added during assistant merge so "修改原文风"
 * pre-fills the user's just-edited prose instead of discarding it or writing heading syntax back
 * into raw block content. Fails closed (`ambiguous = true`) whenever unwrapping is not lossless.
 */
private fun unwrapDraftForSourceBlock(
    detail: DistillStyleDetail,
    block: DistillBlock,
    baselineContent: String,
    draftContent: String,
): LinkedSourceUnwrapResult {
    if (baselineContent == block.content) {
        return LinkedSourceUnwrapResult(prefill = draftContent, ambiguous = false)
    }
    val baseFormat = detail.outputFormat ?: detail.templateSnapshot?.outputFormat ?: DistillOutputFormat()
    val resolvedFormat = baseFormat.resolveForBlock(block.formatOverride)
    if (DistillFormatRenderer.formatBody(block.content, resolvedFormat) == block.content) {
        val candidateIndices = buildList {
            val allIdx = detail.blocks.indexOfFirst { it.id == block.id }
            if (allIdx >= 0) add(allIdx + 1)
            val previewEntries = DistillFormatRenderer.renderAssistantPreview(
                blocks = detail.blocks.map { it.toFormatInput() },
                outputFormat = baseFormat,
                isSample = false,
                includeDisabled = false,
                includeEmpty = false,
            ).entries
            val renderedIdx = previewEntries.indexOfFirst { it.blockId == block.id }
            if (renderedIdx >= 0 && (renderedIdx + 1) !in this) add(renderedIdx + 1)
        }
        val glue = when (resolvedFormat.headingBodySpacing) {
            DistillHeadingBodySpacing.SINGLE_NEWLINE -> "\n"
            DistillHeadingBodySpacing.BLANK_LINE -> "\n\n"
            DistillHeadingBodySpacing.INLINE_COLON -> "："
        }
        for (displayIdx in candidateIndices) {
            val heading = DistillFormatRenderer.renderHeading(block.title, displayIdx, resolvedFormat)
            val headingPrefix = if (heading.isNotEmpty()) "$heading$glue" else ""
            val expectedRendered = if (block.content.isEmpty()) heading else "$headingPrefix${block.content}"
            if (expectedRendered == baselineContent) {
                return when {
                    headingPrefix.isEmpty() -> LinkedSourceUnwrapResult(prefill = draftContent, ambiguous = false)
                    draftContent.startsWith(headingPrefix) -> LinkedSourceUnwrapResult(
                        prefill = draftContent.removePrefix(headingPrefix),
                        ambiguous = false,
                    )
                    draftContent == heading -> LinkedSourceUnwrapResult(prefill = "", ambiguous = false)
                    else -> LinkedSourceUnwrapResult(prefill = block.content, ambiguous = true)
                }
            }
        }
    }
    return LinkedSourceUnwrapResult(prefill = block.content, ambiguous = true)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LinkedSourceEditor(conflict: PromptDraftConflict, onSaved: () -> Unit) {
    val source = conflict.linkedSource ?: return
    val styleId = source.styleId ?: return
    val repository: DistillRepository = koinInject()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val stateKey = Triple(conflict.entryId, styleId, source.blockId)

    var style by remember(stateKey) { mutableStateOf<DistillStyleDetail?>(null) }
    var value by remember(stateKey) { mutableStateOf("") }
    var unwrapAmbiguous by remember(stateKey) { mutableStateOf(false) }
    var showOriginalCompare by remember(stateKey) { mutableStateOf(false) }
    var busy by remember(stateKey) { mutableStateOf(false) }
    var statusMessage by remember(stateKey) { mutableStateOf<String?>(null) }
    val latestDraftContent by rememberUpdatedState(conflict.draftContent)
    val latestBaselineContent by rememberUpdatedState(conflict.baselineContent)

    val current = style
    val block = current?.blocks?.firstOrNull { it.id == source.blockId }
    if (current != null && block != null) {
        if (unwrapAmbiguous) {
            Text(
                text = stringResource(R.string.distill_prompt_source_unwrap_conflict),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(
                onClick = { showOriginalCompare = !showOriginalCompare },
            ) {
                Text(stringResource(R.string.distill_prompt_source_compare_toggle))
            }
            if (unwrapAmbiguous) {
                TextButton(
                    onClick = { value = latestDraftContent },
                    enabled = !busy,
                ) {
                    Text(stringResource(R.string.distill_prompt_source_use_assistant_text))
                }
            }
            if (value != block.content) {
                TextButton(
                    onClick = { value = block.content },
                    enabled = !busy,
                ) {
                    Text(stringResource(R.string.distill_prompt_source_restore_original))
                }
            }
        }
        if (showOriginalCompare) {
            PromptConflictTextBox(
                label = stringResource(R.string.distill_prompt_source_original_label),
                text = block.content,
                highlighted = false,
            )
        }
        val unnamedBlock = stringResource(R.string.distill_candidate_unnamed_block)
        OutlinedTextField(
            value = value,
            onValueChange = { value = it },
            label = {
                Text("${current.name.ifBlank { stringResource(R.string.distill_untitled) }} · ${block.title.ifBlank { unnamedBlock }}")
            },
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
            maxLines = 10,
            enabled = !busy,
        )
    }
    statusMessage?.let { msg ->
        Text(
            text = msg,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    OutlinedButton(
        enabled = !busy && (block == null || block.content != value),
        onClick = {
            busy = true
            statusMessage = null
            scope.launch {
                try {
                    if (current == null || block == null) {
                        val detail = repository.getStyleDetail(styleId, includeSourceText = false)
                        val original = detail?.blocks?.firstOrNull { it.id == source.blockId }
                        if (detail == null || original == null) {
                            style = null
                            statusMessage = context.getString(R.string.distill_save_failed)
                        } else {
                            val unwrapped = unwrapDraftForSourceBlock(
                                detail = detail,
                                block = original,
                                baselineContent = latestBaselineContent,
                                draftContent = latestDraftContent,
                            )
                            style = detail
                            value = unwrapped.prefill
                            unwrapAmbiguous = unwrapped.ambiguous
                            showOriginalCompare = unwrapped.ambiguous
                        }
                    } else {
                        val submittedDraft = latestDraftContent
                        val update = repository.updateStyle(
                            DistillStyleUpdateRequest(
                                operationId = Uuid.random().toString(),
                                styleId = styleId,
                                baseRevision = current.revision,
                                blockPatches = listOf(
                                    DistillBlockPatch(
                                        blockId = block.id,
                                        action = DistillBlockPatchAction.UPDATE,
                                        content = DistillFieldChange(block.content, value),
                                    ),
                                ),
                            ),
                        )
                        when (update) {
                            is DistillStyleUpdateResult.Applied -> {
                                toaster.show(context.getString(R.string.distill_follow_source_saved), type = ToastType.Info)
                                if (latestDraftContent == submittedDraft) {
                                    onSaved()
                                } else {
                                    style = update.style
                                    statusMessage = context.getString(R.string.distill_prompt_source_changed_warning)
                                }
                            }
                            is DistillStyleUpdateResult.PartialConflict -> {
                                // Keep user's typed value intact while refreshing base style for review & retry.
                                style = update.style
                                showOriginalCompare = true
                                statusMessage = context.getString(R.string.distill_prompt_source_conflict_kept)
                            }
                            is DistillStyleUpdateResult.NotFound -> {
                                style = null
                                statusMessage = context.getString(R.string.distill_save_failed)
                            }
                        }
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    statusMessage = context.getString(R.string.distill_save_failed)
                } finally {
                    busy = false
                }
            }
        },
    ) {
        Text(stringResource(if (block == null) R.string.distill_follow_source_edit else R.string.distill_save))
    }
}

@Composable
private fun PromptConflictTextBox(
    label: String,
    text: String,
    highlighted: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(
                if (highlighted) colors.primaryContainer.copy(alpha = 0.25f)
                else colors.surfaceContainerLow,
            )
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (highlighted) colors.primary else colors.onSurfaceVariant,
        )
        SelectionContainer {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurface,
            )
        }
    }
}

@Composable
private fun PromptToolbar(
    wide: Boolean,
    tab: PromptTab,
    preview: Boolean,
    single: PromptEntry?,
    count: Int,
    onSelect: (PromptTab) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().height(44.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.weight(1f)) {
            when {
                single != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { onSelect(PromptTab.MERGED) }) {
                        Icon(HugeIcons.ArrowLeft01, null, Modifier.size(16.dp))
                        Text(stringResource(R.string.prompt_layout_back_to_merged), fontSize = 12.sp, maxLines = 1)
                    }
                    Text(entryTitle(single), style = MaterialTheme.typography.titleSmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                wide && !preview -> Text(stringResource(PromptTab.MERGED.label), style = MaterialTheme.typography.titleSmall)
                else -> CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    ConnectedChoiceButtons(
                        options = buildList {
                            if (!wide) add(PromptTab.LIST)
                            add(PromptTab.MERGED)
                            if (preview) add(PromptTab.PREVIEW)
                        },
                        selected = tab,
                        onSelect = onSelect,
                        modifier = if (wide) Modifier.widthIn(max = 240.dp) else Modifier,
                        minHeight = 34.dp,
                    ) { option, _ ->
                        Text(stringResource(option.label), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        Text(stringResource(R.string.prompt_layout_chars, count), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun PromptSettings(
    assistant: Assistant,
    settings: Settings,
    model: Model?,
    onUpdate: ((Assistant) -> Assistant) -> Unit,
) {
    CardGroup {
        switchItem(
            checked = assistant.tavernMode,
            onCheckedChange = { enabled -> onUpdate { it.copy(tavernMode = enabled) } },
        ) { Text(stringResource(R.string.assistant_page_tavern_mode)) }
        switchItem(
            checked = assistant.allowConversationSystemPrompt,
            onCheckedChange = { enabled -> onUpdate { it.copy(allowConversationSystemPrompt = enabled) } },
        ) { Text(stringResource(R.string.assistant_page_allow_conversation_system_prompt)) }
        switchItem(
            checked = assistant.allowConversationPromptInjection,
            onCheckedChange = { enabled -> onUpdate { it.copy(allowConversationPromptInjection = enabled) } },
        ) { Text(stringResource(R.string.assistant_page_allow_conversation_prompt_injection)) }
    }
    if (assistant.tavernMode) TavernScriptSettings(assistant)
    PromptSettingCard(
        title = R.string.assistant_page_message_template,
        summary = assistant.messageTemplate,
        initiallyExpanded = assistant.messageTemplate != DefaultMessageTemplate,
    ) {
        MessageTemplateEditor(assistant, settings, model, onUpdate)
    }
    PromptSettingCard(
        title = R.string.assistant_page_preset_messages,
        summary = stringResource(R.string.prompt_layout_count, assistant.presetMessages.size),
        initiallyExpanded = assistant.presetMessages.isNotEmpty(),
    ) {
        PresetMessagesEditor(assistant, onUpdate)
    }
    val scripts = remember(assistant.promptPreset.extra) { assistant.promptPreset.regexScripts }
    PromptSettingCard(
        title = R.string.assistant_page_regex_title,
        summary = stringResource(R.string.prompt_layout_count, scripts.size),
        initiallyExpanded = scripts.isNotEmpty(),
    ) {
        RegexEditor(assistant, settings, scripts, onUpdate)
    }
}

@Composable
private fun PromptSettingCard(
    title: Int,
    summary: String,
    initiallyExpanded: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    Card(Modifier.fillMaxWidth(), colors = CustomColors.cardColorsOnSurfaceContainer) {
        Row(
            Modifier.fillMaxWidth().height(46.dp).clickable { expanded = !expanded }
                .padding(horizontal = AppSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(stringResource(title), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(summary, Modifier.widthIn(max = 100.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(
                if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                stringResource(if (expanded) R.string.prompt_layout_collapse else R.string.prompt_layout_expand),
                Modifier.size(17.dp),
            )
        }
        if (expanded) {
            Column(
                modifier = Modifier.padding(start = AppSpacing.sm, end = AppSpacing.sm, bottom = AppSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
                content = content,
            )
        }
    }
}

@Composable
private fun MessageTemplateEditor(
    assistant: Assistant,
    settings: Settings,
    model: Model?,
    onUpdate: ((Assistant) -> Assistant) -> Unit,
) {
    val missing = stringResource(R.string.assistant_page_message_template_missing_message)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.assistant_page_message_template_desc),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
        )
        IconButton(
            onClick = { onUpdate { it.copy(messageTemplate = DefaultMessageTemplate) } },
            enabled = assistant.messageTemplate != DefaultMessageTemplate,
        ) {
            Icon(HugeIcons.Refresh03, stringResource(R.string.assistant_page_restore_default_prompt))
        }
    }
    Text(
        buildAnnotatedString {
            append(stringResource(R.string.assistant_page_template_variables_label))
            append(" ")
            val variables = listOf(
                R.string.assistant_page_template_variable_role to "{{ role }}",
                R.string.assistant_page_template_variable_message to DefaultMessageTemplate,
                R.string.assistant_page_template_variable_time to "{{ time }}",
                R.string.assistant_page_template_variable_date to "{{ date }}",
            )
            variables.forEachIndexed { index, (label, value) ->
                if (index > 0) append(", ")
                append(stringResource(label))
                append(": ")
                withStyle(SpanStyle(color = MaterialTheme.colorScheme.primary)) { append(value) }
            }
        },
        style = MaterialTheme.typography.bodySmall,
    )
    CommitOnDoneTextField(
        value = assistant.messageTemplate,
        onCommit = { template -> onUpdate { it.copy(messageTemplate = template) } },
        modifier = Modifier.fillMaxWidth(),
        minLines = 5,
        maxLines = 15,
        isError = { DefaultMessageTemplate !in it },
        supportingText = { if (DefaultMessageTemplate !in it) Text(missing) },
        textStyle = LocalTextStyle.current.copy(fontSize = 12.sp, fontFamily = JetbrainsMono, lineHeight = 16.sp),
    )
    TemplatePreview(assistant, settings, model)
}

@Composable
internal fun TemplatePreview(assistant: Assistant, settings: Settings, model: Model?) {
    val context = LocalContext.current
    val transformer = koinInject<TemplateTransformer>()
    Column(
        modifier = Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surface).padding(8.dp),
    ) {
        Text(stringResource(R.string.assistant_page_template_preview), style = MaterialTheme.typography.titleSmall)
        val user = stringResource(R.string.assistant_page_template_preview_user)
        val bot = stringResource(R.string.assistant_page_template_preview_assistant)
        val messages = remember(user, bot) { listOf(UIMessage.user(user), UIMessage.assistant(bot)) }
        val preview by produceState<UiState<List<UIMessage>>>(
            UiState.Success(messages), assistant.messageTemplate, messages, model,
        ) {
            value = runCatching {
                UiState.Success(
                    transformer.transform(
                        ctx = TransformerContext(
                            context = context,
                            model = model ?: Model(),
                            assistant = assistant,
                            settings = settings,
                        ),
                        messages = messages,
                    )
                )
            }.getOrElse { UiState.Error(it) }
        }
        preview.onError { Text(it.message ?: it.javaClass.name, color = MaterialTheme.colorScheme.error) }
        preview.onSuccess { results ->
            ChatFontProvider(displaySetting = settings.displaySetting) {
                results.forEach { message ->
                    ChatMessage(
                        node = message.toMessageNode(),
                        onFork = {},
                        onRegenerate = {},
                        onEdit = {},
                        onShare = {},
                        onDelete = {},
                        onUpdate = {},
                        lastMessage = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun PresetMessagesEditor(assistant: Assistant, onUpdate: ((Assistant) -> Assistant) -> Unit) {
    Text(stringResource(R.string.assistant_page_preset_messages_desc), style = MaterialTheme.typography.bodySmall)
    assistant.presetMessages.forEach { message ->
        key(message.id) {
            fun change(transform: (UIMessage) -> UIMessage) {
                onUpdate { latest ->
                    latest.copy(presetMessages = latest.presetMessages.map { if (it.id == message.id) transform(it) else it })
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Select(
                    options = listOf(MessageRole.USER, MessageRole.ASSISTANT),
                    selectedOption = message.role,
                    onOptionSelected = { role -> change { it.copy(role = role) } },
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = {
                        onUpdate { latest -> latest.copy(presetMessages = latest.presetMessages.filterNot { it.id == message.id }) }
                    },
                ) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.delete))
                }
            }
            CommitOnDoneTextField(
                value = message.toText(),
                onCommit = { text -> change { it.copy(parts = listOf(UIMessagePart.Text(text))) } },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 6,
            )
        }
    }
    Button(
        onClick = {
            onUpdate { latest ->
                val nextRole = if (latest.presetMessages.lastOrNull()?.role == MessageRole.USER) {
                    MessageRole.ASSISTANT
                } else MessageRole.USER
                latest.copy(presetMessages = latest.presetMessages + UIMessage(
                    role = nextRole,
                    parts = listOf(UIMessagePart.Text("")),
                ))
            }
        },
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
    ) {
        Icon(HugeIcons.Add01, stringResource(R.string.add))
    }
}

@Composable
private fun RegexEditor(
    assistant: Assistant,
    settings: Settings,
    scripts: List<RegexScript>,
    onUpdate: ((Assistant) -> Assistant) -> Unit,
) {
    Text(stringResource(R.string.assistant_page_regex_desc), style = MaterialTheme.typography.bodySmall)
    val haptic = LocalHapticFeedback.current
    val latestAssistant by rememberUpdatedState(assistant)
    val latestUpdate by rememberUpdatedState(onUpdate)
    fun updateScripts(next: List<RegexScript>) {
        latestUpdate { it.copy(promptPreset = it.promptPreset.withRegexScripts(next)) }
    }
    ReorderableColumn(
        list = scripts,
        onSettle = { fromIndex, toIndex ->
            val latest = latestAssistant.promptPreset.regexScripts
            updateScripts(latest.toMutableList().apply { add(toIndex, removeAt(fromIndex)) })
        },
        verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
    ) { index, regex, isDragging ->
        key(regex.id.ifEmpty { index.toString() }) {
            ReorderableItem(modifier = Modifier.fillMaxWidth()) {
                RegexScriptCard(
                    script = regex,
                    settings = settings,
                    assistant = assistant,
                    onChange = { changed -> updateScripts(scripts.mapIndexed { i, old -> if (i == index) changed else old }) },
                    onDelete = { updateScripts(scripts.filterIndexed { i, _ -> i != index }) },
                    modifier = Modifier.scale(if (isDragging) .95f else 1f),
                    dragHandleModifier = Modifier.size(48.dp).longPressDraggableHandle(
                        enabled = scripts.size > 1,
                        onDragStarted = { haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate) },
                        onDragStopped = { haptic.performHapticFeedback(HapticFeedbackType.GestureEnd) },
                    ),
                )
            }
        }
    }
    val newScriptName = stringResource(R.string.regex_script_new)
    Button(
        onClick = { updateScripts(scripts + newRegexScript(newScriptName)) },
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
    ) {
        Icon(HugeIcons.Add01, stringResource(R.string.add))
    }
}

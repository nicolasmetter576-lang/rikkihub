package me.rerere.rikkihub.ui.pages.distill

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.distill.DistillBuiltInTemplates
import me.rerere.rikkihub.data.distill.DistillConfig
import me.rerere.rikkihub.data.distill.DistillConfigPatch
import me.rerere.rikkihub.data.distill.DistillConfigUpdateResult
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillFieldConflict
import me.rerere.rikkihub.data.distill.DistillGeneration
import me.rerere.rikkihub.data.distill.DistillHabitService
import me.rerere.rikkihub.data.distill.DistillModelResolution
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillOutputFormat
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTemplateSaveRequest
import me.rerere.rikkihub.data.distill.DistillTemplateSaveResult
import me.rerere.rikkihub.data.distill.DistillTransportMode
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.utils.plus

private enum class DistillSettingsSection {
    HOME,
    TEMPLATES,
    TEMPLATE_EDITOR,
    HABIT_REFERENCE,
    DEFAULT_FORMAT_PREVIEW,
}

/** Unsaved template edits outlive this page: opening providers or the library disposes its composition. */
private val settingsTemplateWorkCopies = mutableStateMapOf<String, TemplateEditorSessionState>()

private data class ConfigConflictState(
    val base: DistillConfig,
    val patch: DistillConfigPatch,
    val latest: DistillConfig,
    val conflicts: List<DistillFieldConflict> = emptyList(),
)

@Composable
private fun distillTemplateDisplayName(template: DistillTemplate): String = when (template.id) {
    DistillTemplate.BUILTIN_BRIEF_ID -> stringResource(R.string.distill_template_brief)
    DistillTemplate.BUILTIN_DETAILED_ID -> stringResource(R.string.distill_template_detailed)
    DistillTemplate.BUILTIN_PROFESSIONAL_ID -> stringResource(R.string.distill_template_professional)
    else -> template.name
}

/**
 * Full settings & template management screen mounted at `Screen.SettingDistill`
 * (`设置 → 写作 → 炼丹炉`, also enterable from the Forge / Source workspace without losing draft input).
 *
 * - Home fits all five entries (default model, model habit reference, default output format,
 *   templates with count, open style library) on a single 360×800dp screen at default font size.
 * - Default model & default output format expand in-place; templates, template editor, habit
 *   reference, and dual preview navigate as in-page sub-content with zero stacked modal sheets.
 * - Back always peels one layer at a time while preserving uncommitted template working copies,
 *   list anchors, scroll offsets, and conflict states.
 * - Every config edit submits `(base, patch)` carrying only the edited field(s) so concurrent
 *   updates on unrelated fields merge cleanly.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TemplateSettingsContent(
    state: DistillUiState,
    settings: Settings,
    builtIns: DistillBuiltInTemplates,
    onSaveConfig: suspend (base: DistillConfig, patch: DistillConfigPatch) -> DistillConfigUpdateResult?,
    onSaveTemplate: suspend (DistillTemplateSaveRequest) -> DistillTemplateSaveResult,
    onDeleteTemplate: suspend (templateId: String) -> Boolean,
    onRestoreDeletedTemplate: suspend (templateId: String) -> Boolean,
    onCopyText: (String) -> Unit,
    onShowMessage: (text: String, isError: Boolean, undoLabel: String?, onUndo: (() -> Unit)?) -> Unit,
    onOpenProviders: () -> Unit,
    onOpenLibrary: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    habitService: DistillHabitService? = null,
    onImportTemplate: (() -> Unit)? = null,
    onExportTemplate: ((DistillTemplate) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val configSaveMutex = remember { Mutex() }
    val latestStateConfig by rememberUpdatedState(state.config)
    val latestOnSaveConfig by rememberUpdatedState(onSaveConfig)

    var activeSection by remember { mutableStateOf(DistillSettingsSection.HOME) }
    val homeListState = rememberLazyListState()
    val templatesListState = rememberLazyListState()

    var defaultModelExpanded by remember { mutableStateOf(false) }
    var defaultFormatExpanded by remember { mutableStateOf(false) }
    var editingTemplateId by remember { mutableStateOf<String?>(null) }
    var editingTemplateOpenConfig by remember { mutableStateOf(state.config) }
    val templateWorkCopies = settingsTemplateWorkCopies
    val templateScrollStates = remember { mutableMapOf<String, ScrollState>() }
    var templateSaving by remember { mutableStateOf(false) }
    val templateConflicts = remember { mutableStateMapOf<String, DistillTemplateSaveResult.Conflict>() }
    var habitPendingDeleteKey by remember { mutableStateOf<String?>(null) }

    var configConflict by remember { mutableStateOf<ConfigConflictState?>(null) }
    var topMenuExpanded by remember { mutableStateOf(false) }
    var newTemplateMenuExpanded by remember { mutableStateOf(false) }
    var rowMenuTemplateId by remember { mutableStateOf<String?>(null) }

    // Per-field own-write trackers: each only updates the exact field THIS client confirmed writing,
    // so rapid sequential edits on one field never self-conflict AND never impersonate another
    // field's concurrent remote value as an original baseline.
    var ownSavedModel by remember { mutableStateOf<Pair<Long, DistillModelSelection?>?>(null) }
    var ownSavedTemplateId by remember { mutableStateOf<Pair<Long, String>?>(null) }
    var ownSavedOutputFormat by remember { mutableStateOf<Pair<Long, DistillOutputFormat>?>(null) }

    var formatDraft by remember { mutableStateOf(state.config.defaultOutputFormat) }
    var formatEditBase by remember { mutableStateOf(state.config) }
    var formatEditingDirty by remember { mutableStateOf(false) }

    LaunchedEffect(state.config) {
        if (!formatEditingDirty && configConflict == null) {
            formatDraft = state.config.defaultOutputFormat
            formatEditBase = state.config
        }
    }

    val allTemplates = remember(builtIns, state.templates) {
        builtIns.all + state.templates.filterNot {
            it.builtIn || DistillTemplate.isBuiltInId(it.id)
        }
    }
    val editingTemplate = editingTemplateId?.let { id ->
        allTemplates.firstOrNull { it.id == id } ?: templateWorkCopies[id]?.baseSnapshot
    }
    val defaultTemplate = remember(state.config.defaultTemplateId, allTemplates, builtIns) {
        allTemplates.firstOrNull { it.id == state.config.defaultTemplateId } ?: builtIns.brief
    }
    val hasAnyUnsavedTemplate = allTemplates.any { templateWorkCopies[it.id]?.hasChanges == true }

    // Refresh clean (unmodified) open working copies when a template updates remotely.
    LaunchedEffect(allTemplates) {
        val byId = allTemplates.associateBy { it.id }
        templateWorkCopies.keys.toList().forEach { id ->
            val current = byId[id]
            val copy = templateWorkCopies[id]
            if (current != null && copy != null && !copy.hasChanges &&
                current.revision != copy.baseSnapshot.revision
            ) {
                templateWorkCopies[id] = copy.copy(baseSnapshot = current, draft = current)
            }
        }
        if (activeSection == DistillSettingsSection.TEMPLATE_EDITOR && editingTemplate == null) {
            activeSection = DistillSettingsSection.TEMPLATES
        }
    }

    val savedToast = stringResource(R.string.distill_saved)
    val saveFailedToast = stringResource(R.string.distill_save_failed)
    val undoLabel = stringResource(R.string.distill_undo)

    fun openTemplateEditor(template: DistillTemplate) {
        editingTemplateOpenConfig = latestStateConfig
        editingTemplateId = template.id
        if (template.id !in templateWorkCopies) {
            templateWorkCopies[template.id] = TemplateEditorSessionState.initial(template)
        }
        activeSection = DistillSettingsSection.TEMPLATE_EDITOR
    }

    fun resolveFieldScopedBase(
        base: DistillConfig,
        patch: DistillConfigPatch,
        useOwnFieldBaseIfNewer: Boolean,
    ): DistillConfig {
        if (!useOwnFieldBaseIfNewer) return base
        var resolved = base
        if (patch.updateDefaultModel) {
            ownSavedModel?.takeIf { it.first > base.revision }?.let { (_, modelVal) ->
                resolved = resolved.copy(defaultModel = modelVal)
            }
        }
        if (patch.defaultTemplateId != null) {
            ownSavedTemplateId?.takeIf { it.first > base.revision }?.let { (_, tplVal) ->
                resolved = resolved.copy(defaultTemplateId = tplVal)
            }
        }
        if (patch.defaultOutputFormat != null) {
            ownSavedOutputFormat?.takeIf { it.first > base.revision }?.let { (_, fmtVal) ->
                resolved = resolved.copy(defaultOutputFormat = fmtVal)
            }
        }
        return resolved
    }

    fun recordOwnConfirmedFields(
        confirmed: DistillConfig,
        patch: DistillConfigPatch,
        appliedFields: Set<String>?,
    ) {
        if (patch.updateDefaultModel && (appliedFields == null || "defaultModel" in appliedFields)) {
            ownSavedModel = confirmed.revision to confirmed.defaultModel
        }
        if (patch.defaultTemplateId != null && (appliedFields == null || "defaultTemplateId" in appliedFields)) {
            ownSavedTemplateId = confirmed.revision to confirmed.defaultTemplateId
        }
        if (patch.defaultOutputFormat != null && (appliedFields == null || "defaultOutputFormat" in appliedFields)) {
            ownSavedOutputFormat = confirmed.revision to confirmed.defaultOutputFormat
        }
    }

    fun persistConfigPatch(
        base: DistillConfig,
        patch: DistillConfigPatch,
        showSavedToast: Boolean = false,
        useOwnFieldBaseIfNewer: Boolean = true,
        onApplied: ((DistillConfig) -> Unit)? = null,
    ) {
        scope.launch {
            configSaveMutex.withLock {
                try {
                    val effectiveBase = resolveFieldScopedBase(
                        base = base,
                        patch = patch,
                        useOwnFieldBaseIfNewer = useOwnFieldBaseIfNewer,
                    )
                    when (val result = latestOnSaveConfig(effectiveBase, patch)) {
                        is DistillConfigUpdateResult.Applied -> {
                            recordOwnConfirmedFields(result.config, patch, appliedFields = null)
                            configConflict = null
                            onApplied?.invoke(result.config)
                            if (showSavedToast) {
                                onShowMessage(savedToast, false, null, null)
                            }
                        }
                        is DistillConfigUpdateResult.PartialConflict -> {
                            recordOwnConfirmedFields(
                                confirmed = result.config,
                                patch = patch,
                                appliedFields = result.appliedFields.toSet(),
                            )
                            configConflict = ConfigConflictState(
                                base = effectiveBase,
                                patch = patch,
                                latest = result.config,
                                conflicts = result.conflicts,
                            )
                        }
                        null -> {
                            onShowMessage(saveFailedToast, true, null, null)
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    onShowMessage(saveFailedToast, true, null, null)
                }
            }
        }
    }

    fun duplicateAndOpen(source: DistillTemplate) {
        if (templateSaving) return
        val copyName = context.getString(R.string.distill_template_duplicate_name, source.name)
        val duplicated = source.duplicateAsUserTemplate(newName = copyName)
        templateSaving = true
        scope.launch {
            try {
                when (val result = onSaveTemplate(DistillTemplateSaveRequest(template = duplicated, baseRevision = null))) {
                    is DistillTemplateSaveResult.Saved -> {
                        templateConflicts.remove(result.template.id)
                        templateWorkCopies[result.template.id] = TemplateEditorSessionState.initial(result.template)
                        openTemplateEditor(result.template)
                        onShowMessage(savedToast, false, null, null)
                    }
                    is DistillTemplateSaveResult.Conflict -> {
                        templateConflicts[result.currentTemplate.id] = result
                    }
                    is DistillTemplateSaveResult.BuiltInReadOnly -> {
                        onShowMessage(saveFailedToast, true, null, null)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                onShowMessage(saveFailedToast, true, null, null)
            } finally {
                templateSaving = false
            }
        }
    }

    val currentEditorWorkCopy = editingTemplate?.let { tpl ->
        templateWorkCopies[tpl.id] ?: TemplateEditorSessionState.initial(tpl)
    }

    val canPopInPage = when (activeSection) {
        DistillSettingsSection.HOME -> defaultModelExpanded || defaultFormatExpanded
        DistillSettingsSection.TEMPLATES,
        DistillSettingsSection.TEMPLATE_EDITOR,
        DistillSettingsSection.HABIT_REFERENCE,
        DistillSettingsSection.DEFAULT_FORMAT_PREVIEW -> true
    }

    fun handleBack() {
        when (activeSection) {
            DistillSettingsSection.DEFAULT_FORMAT_PREVIEW -> {
                activeSection = DistillSettingsSection.HOME
            }
            DistillSettingsSection.HABIT_REFERENCE -> {
                if (habitPendingDeleteKey != null) {
                    habitPendingDeleteKey = null
                } else {
                    activeSection = DistillSettingsSection.HOME
                }
            }
            DistillSettingsSection.TEMPLATE_EDITOR -> {
                val id = editingTemplateId
                val workCopy = id?.let { templateWorkCopies[it] }
                val popped = workCopy?.popInnerLayer()
                if (id != null && popped != null) {
                    templateWorkCopies[id] = popped
                } else {
                    if (id != null && workCopy != null && !workCopy.hasChanges) {
                        templateWorkCopies.remove(id)
                    }
                    activeSection = DistillSettingsSection.TEMPLATES
                }
            }
            DistillSettingsSection.TEMPLATES -> {
                activeSection = DistillSettingsSection.HOME
            }
            DistillSettingsSection.HOME -> {
                when {
                    defaultFormatExpanded -> defaultFormatExpanded = false
                    defaultModelExpanded -> defaultModelExpanded = false
                    else -> onBack()
                }
            }
        }
    }

    BackHandler(enabled = canPopInPage, onBack = ::handleBack)

    // Resolved default model summary for the collapsed 54dp HOME row
    val modelResolution = remember(settings, state.config.defaultModel) {
        DistillGeneration.resolveTarget(
            settings = settings,
            configDefaultSelection = state.config.defaultModel,
        )
    }
    val modelSummaryText = when (modelResolution) {
        is DistillModelResolution.Ready -> {
            val target = modelResolution.target
            val transport = when (target.transport) {
                DistillTransportMode.AGY_STREAM -> stringResource(R.string.agy_provider)
                DistillTransportMode.API_STREAM -> stringResource(R.string.distill_source_stream_on)
                DistillTransportMode.API_NON_STREAM -> stringResource(R.string.distill_source_stream_off)
            }
            val modelName = target.selectionSnapshot.modelName
                ?.takeIf { it.isNotBlank() }
                ?: target.model.displayName.ifBlank { target.model.modelId }
            val parts = listOfNotNull(
                modelName.takeIf { it.isNotBlank() },
                target.selectionSnapshot.thinkingEffort?.takeIf { it.isNotBlank() },
                transport,
                stringResource(R.string.distill_source_model_follow_chat).takeIf { target.usedFallbackChatModel },
            )
            parts.joinToString(" · ")
        }
        is DistillModelResolution.Unavailable -> {
            if (modelResolution.errorCode == DistillErrorCodes.NO_MODEL) {
                stringResource(R.string.distill_settings_model_unconfigured)
            } else {
                stringResource(R.string.distill_settings_model_unavailable_short)
            }
        }
    }
    val modelHasIssue = modelResolution is DistillModelResolution.Unavailable &&
        modelResolution.errorCode != DistillErrorCodes.NO_MODEL

    val topBarTitle = when (activeSection) {
        DistillSettingsSection.HOME -> stringResource(R.string.distill_settings_title)
        DistillSettingsSection.TEMPLATES -> stringResource(R.string.distill_settings_section_templates)
        DistillSettingsSection.TEMPLATE_EDITOR -> {
            if (currentEditorWorkCopy?.showPreview == true) {
                stringResource(R.string.distill_preview_title)
            } else {
                editingTemplate?.let { tpl ->
                    val draftName = currentEditorWorkCopy?.draft?.name.orEmpty()
                    if (tpl.builtIn) distillTemplateDisplayName(tpl)
                    else draftName.ifBlank { distillTemplateDisplayName(tpl) }
                } ?: stringResource(R.string.distill_settings_section_templates)
            }
        }
        DistillSettingsSection.HABIT_REFERENCE -> stringResource(R.string.distill_habit_title)
        DistillSettingsSection.DEFAULT_FORMAT_PREVIEW -> stringResource(R.string.distill_preview_title)
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            AppTopBar(
                title = {
                    Text(
                        text = topBarTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = { BackButton(onClick = ::handleBack) },
                actions = {
                    when (activeSection) {
                        DistillSettingsSection.HOME -> {
                            if (onImportTemplate != null) {
                                Box {
                                    IconButton(
                                        onClick = { topMenuExpanded = true },
                                        modifier = Modifier.testTag("distill_settings_more"),
                                    ) {
                                        Icon(
                                            HugeIcons.MoreVertical,
                                            stringResource(R.string.more_options),
                                            modifier = Modifier.size(19.dp),
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = topMenuExpanded,
                                        onDismissRequest = { topMenuExpanded = false },
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.distill_exchange_template_import)) },
                                            onClick = {
                                                topMenuExpanded = false
                                                onImportTemplate()
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        DistillSettingsSection.TEMPLATES -> {
                            Box {
                                TextButton(
                                    onClick = { newTemplateMenuExpanded = true },
                                    enabled = !templateSaving,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("distill_settings_templates_new_menu"),
                                ) {
                                    Icon(HugeIcons.Add01, null, modifier = Modifier.size(16.dp))
                                    Text(
                                        text = stringResource(R.string.distill_settings_templates_new),
                                        fontSize = 13.sp,
                                        lineHeight = 18.sp,
                                        modifier = Modifier.padding(start = 3.dp),
                                    )
                                }
                                DropdownMenu(
                                    expanded = newTemplateMenuExpanded,
                                    onDismissRequest = { newTemplateMenuExpanded = false },
                                ) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.distill_template_new_from_brief)) },
                                        onClick = {
                                            newTemplateMenuExpanded = false
                                            duplicateAndOpen(builtIns.brief)
                                        },
                                        modifier = Modifier.testTag("distill_settings_new_from_brief"),
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.distill_template_new_from_detailed)) },
                                        onClick = {
                                            newTemplateMenuExpanded = false
                                            duplicateAndOpen(builtIns.detailed)
                                        },
                                        modifier = Modifier.testTag("distill_settings_new_from_detailed"),
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.distill_template_new_from_professional)) },
                                        onClick = {
                                            newTemplateMenuExpanded = false
                                            duplicateAndOpen(builtIns.professional)
                                        },
                                        modifier = Modifier.testTag("distill_settings_new_from_professional"),
                                    )
                                }
                            }
                            if (onImportTemplate != null) {
                                Box {
                                    IconButton(
                                        onClick = { topMenuExpanded = true },
                                        modifier = Modifier.testTag("distill_settings_templates_more"),
                                    ) {
                                        Icon(
                                            HugeIcons.MoreVertical,
                                            stringResource(R.string.more_options),
                                            modifier = Modifier.size(19.dp),
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = topMenuExpanded,
                                        onDismissRequest = { topMenuExpanded = false },
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.distill_exchange_template_import)) },
                                            onClick = {
                                                topMenuExpanded = false
                                                onImportTemplate()
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        DistillSettingsSection.TEMPLATE_EDITOR -> {
                            val tpl = editingTemplate
                            val workCopy = currentEditorWorkCopy
                            if (tpl != null && workCopy != null && !workCopy.showPreview) {
                                TextButton(
                                    onClick = {
                                        templateWorkCopies[tpl.id] = workCopy.copy(
                                            showPreview = true,
                                            previewInitialTab = if (workCopy.activeTab == TemplateEditorSectionTab.FORMAT) {
                                                DistillPreviewTab.TO_ASSISTANT
                                            } else {
                                                DistillPreviewTab.TO_MODEL
                                            },
                                        )
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("distill_template_top_preview"),
                                ) {
                                    Icon(HugeIcons.Eye, null, modifier = Modifier.size(15.dp))
                                    Text(
                                        text = stringResource(R.string.distill_preview_title),
                                        fontSize = 13.sp,
                                        lineHeight = 18.sp,
                                        modifier = Modifier.padding(start = 4.dp),
                                    )
                                }
                            }
                        }

                        DistillSettingsSection.HABIT_REFERENCE,
                        DistillSettingsSection.DEFAULT_FORMAT_PREVIEW -> Unit
                    }
                },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { contentPadding ->
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            when (activeSection) {
                DistillSettingsSection.HOME -> {
                    LazyColumn(
                        state = homeListState,
                        modifier = Modifier
                            .fillMaxSize()
                            .consumeWindowInsets(contentPadding)
                            .imePadding(),
                        contentPadding = contentPadding + PaddingValues(
                            horizontal = AppSpacing.sm,
                            vertical = AppSpacing.xs,
                        ),
                    ) {
                        configConflict?.let { conflict ->
                            item("config_conflict") {
                                val shape = RoundedCornerShape(LocalDesign.current.corner)
                                Surface(
                                    shape = shape,
                                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = 12.dp)
                                        .amoledOutline(shape)
                                        .testTag("distill_settings_config_conflict"),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.distill_conflict_title),
                                            fontSize = 14.5.sp,
                                            lineHeight = 19.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                        Text(
                                            text = stringResource(R.string.distill_conflict_desc),
                                            fontSize = 12.sp,
                                            lineHeight = 17.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            DistillSettingsChip(
                                                label = stringResource(R.string.distill_conflict_keep_mine),
                                                selected = false,
                                                onClick = {
                                                    persistConfigPatch(
                                                        base = conflict.latest,
                                                        patch = conflict.patch,
                                                        showSavedToast = true,
                                                        useOwnFieldBaseIfNewer = false,
                                                        onApplied = { saved ->
                                                            formatEditingDirty = false
                                                            formatDraft = saved.defaultOutputFormat
                                                            formatEditBase = saved
                                                        },
                                                    )
                                                },
                                            )
                                            DistillSettingsChip(
                                                label = stringResource(R.string.distill_conflict_keep_latest),
                                                selected = false,
                                                onClick = {
                                                    configConflict = null
                                                    formatEditingDirty = false
                                                    formatDraft = latestStateConfig.defaultOutputFormat
                                                    formatEditBase = latestStateConfig
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Group 1: Defaults (Default model, Habit reference, Default output format)
                        item("group_defaults_title") {
                            SettingsGroupTitle(
                                text = stringResource(R.string.distill_settings_home_group_defaults),
                                topPadding = 4.dp,
                            )
                        }

                        // 1. Default Model (54dp row, expands in-place)
                        item("entry_default_model") {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 54.dp)
                                        .clickable { defaultModelExpanded = !defaultModelExpanded }
                                        .padding(vertical = 8.dp)
                                        .testTag("distill_settings_toggle_default_model"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.distill_settings_section_model),
                                            fontSize = 14.5.sp,
                                            lineHeight = 20.sp,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = modelSummaryText,
                                            fontSize = 12.sp,
                                            lineHeight = 17.sp,
                                            color = if (modelHasIssue) {
                                                MaterialTheme.colorScheme.error
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Icon(
                                        imageVector = if (defaultModelExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                                if (defaultModelExpanded) {
                                    val shape = RoundedCornerShape(LocalDesign.current.corner)
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(bottom = 10.dp)
                                            .clip(shape)
                                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                            .amoledOutline(shape)
                                            .padding(10.dp),
                                    ) {
                                        SourceModelPickerContent(
                                            settings = settings,
                                            selection = state.config.defaultModel,
                                            configDefault = null,
                                            isSettingsDefaultMode = true,
                                            onSelectionChange = { nextModel ->
                                                val base = state.config
                                                persistConfigPatch(
                                                    base = base,
                                                    patch = DistillConfigPatch(
                                                        updateDefaultModel = true,
                                                        defaultModel = nextModel,
                                                    ),
                                                )
                                            },
                                            onOpenProviders = onOpenProviders,
                                        )
                                    }
                                }
                            }
                        }

                        // 2. Model Habit Reference (54dp row, navigates in-page)
                        if (habitService != null) {
                            item("entry_habit_reference") {
                                DistillSettingsDivider()
                                DistillHabitSettingsCard(
                                    config = state.config,
                                    settings = settings,
                                    habitService = habitService,
                                    onOpenSheet = {
                                        habitPendingDeleteKey = null
                                        activeSection = DistillSettingsSection.HABIT_REFERENCE
                                    },
                                    onShowMessage = onShowMessage,
                                )
                            }
                        }

                        // 3. Default Output Format (54dp row, expands in-place with live preview)
                        item("entry_default_format") {
                            DistillSettingsDivider()
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 54.dp)
                                        .clickable { defaultFormatExpanded = !defaultFormatExpanded }
                                        .padding(vertical = 8.dp)
                                        .testTag("distill_settings_toggle_default_format"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.distill_settings_section_default_format),
                                            fontSize = 14.5.sp,
                                            lineHeight = 20.sp,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = distillFormatCompactSummary(formatDraft),
                                            fontSize = 12.sp,
                                            lineHeight = 17.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    TextButton(
                                        onClick = { activeSection = DistillSettingsSection.DEFAULT_FORMAT_PREVIEW },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        modifier = Modifier.testTag("distill_settings_preview_format"),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.distill_preview_title),
                                            fontSize = 13.sp,
                                            lineHeight = 18.sp,
                                        )
                                    }
                                    Icon(
                                        imageVector = if (defaultFormatExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                                if (defaultFormatExpanded) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 4.dp, bottom = 10.dp),
                                    ) {
                                        TemplateFormatEditorSection(
                                            format = formatDraft,
                                            onFormatChange = { nextFormat ->
                                                val base = formatEditBase
                                                formatDraft = nextFormat
                                                formatEditingDirty = true
                                                persistConfigPatch(
                                                    base = base,
                                                    patch = DistillConfigPatch(defaultOutputFormat = nextFormat),
                                                    onApplied = { saved ->
                                                        formatEditBase = saved
                                                        if (formatDraft == nextFormat) {
                                                            formatEditingDirty = false
                                                            formatDraft = saved.defaultOutputFormat
                                                        }
                                                    },
                                                )
                                            },
                                            onOpenFullPreview = {
                                                activeSection = DistillSettingsSection.DEFAULT_FORMAT_PREVIEW
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        // Group 2: Templates & Style Library
                        item("group_library_title") {
                            Spacer(modifier = Modifier.height(16.dp))
                            SettingsGroupTitle(
                                text = stringResource(R.string.distill_settings_home_group_library),
                                topPadding = 0.dp,
                            )
                        }

                        // 4. Templates (54dp row with default name & total count, navigates in-page)
                        item("entry_templates") {
                            val defaultName = distillTemplateDisplayName(defaultTemplate)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 54.dp)
                                    .clickable { activeSection = DistillSettingsSection.TEMPLATES }
                                    .padding(vertical = 8.dp)
                                    .testTag("distill_settings_templates_entry"),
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
                                            text = stringResource(R.string.distill_settings_section_templates),
                                            fontSize = 14.5.sp,
                                            lineHeight = 20.sp,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (hasAnyUnsavedTemplate) {
                                            DistillSettingsTag(
                                                text = stringResource(R.string.distill_settings_templates_unsaved_badge),
                                                highlighted = true,
                                            )
                                        }
                                    }
                                    Text(
                                        text = stringResource(
                                            R.string.distill_settings_templates_summary,
                                            defaultName,
                                            allTemplates.size,
                                        ),
                                        fontSize = 12.sp,
                                        lineHeight = 17.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Icon(
                                    HugeIcons.ArrowRight01,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }

                        // 5. Open Style Library (42dp single-line row)
                        item("entry_library") {
                            DistillSettingsDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 42.dp)
                                    .clickable(onClick = onOpenLibrary)
                                    .padding(vertical = 8.dp)
                                    .testTag("distill_settings_open_library"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_library_title),
                                    fontSize = 14.5.sp,
                                    lineHeight = 20.sp,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                if (state.styles.isNotEmpty()) {
                                    Text(
                                        text = stringResource(
                                            R.string.distill_settings_library_count,
                                            state.styles.size,
                                        ),
                                        fontSize = 13.sp,
                                        lineHeight = 18.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Icon(
                                    HugeIcons.ArrowRight01,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }

                DistillSettingsSection.TEMPLATES -> {
                    LazyColumn(
                        state = templatesListState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = contentPadding + PaddingValues(
                            horizontal = AppSpacing.sm,
                            vertical = AppSpacing.xs,
                        ),
                    ) {
                        itemsIndexed(
                            items = allTemplates,
                            key = { _, tpl -> tpl.id },
                        ) { index, template ->
                            if (index > 0) DistillSettingsDivider()
                            val isDefault = template.id == state.config.defaultTemplateId
                            val hasUnsaved = templateWorkCopies[template.id]?.hasChanges == true
                            val displayName = distillTemplateDisplayName(template)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 54.dp)
                                    .clickable { openTemplateEditor(template) }
                                    .padding(vertical = 8.dp)
                                    .testTag("distill_settings_template_${template.id}"),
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
                                            text = displayName,
                                            fontSize = 15.sp,
                                            lineHeight = 21.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        DistillSettingsTag(
                                            text = stringResource(
                                                if (template.builtIn) R.string.distill_template_builtin_badge
                                                else R.string.distill_template_custom_badge,
                                            ),
                                            highlighted = !template.builtIn,
                                        )
                                        if (hasUnsaved) {
                                            DistillSettingsTag(
                                                text = stringResource(R.string.distill_settings_templates_unsaved_badge),
                                                highlighted = true,
                                            )
                                        }
                                    }
                                    Text(
                                        text = template.blocks.filter { it.enabled }.joinToString(" · ") { it.title },
                                        fontSize = 12.sp,
                                        lineHeight = 17.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    if (isDefault) {
                                        Icon(
                                            HugeIcons.Tick01,
                                            contentDescription = stringResource(R.string.distill_template_default_badge),
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    } else {
                                        TextButton(
                                            onClick = {
                                                val base = state.config
                                                persistConfigPatch(
                                                    base = base,
                                                    patch = DistillConfigPatch(defaultTemplateId = template.id),
                                                )
                                            },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.distill_template_set_default),
                                                fontSize = 12.sp,
                                                lineHeight = 17.sp,
                                            )
                                        }
                                    }
                                    if (onExportTemplate != null) {
                                        Box {
                                            IconButton(
                                                onClick = { rowMenuTemplateId = template.id },
                                                modifier = Modifier
                                                    .size(36.dp)
                                                    .testTag("distill_settings_template_more_${template.id}"),
                                            ) {
                                                Icon(
                                                    HugeIcons.MoreVertical,
                                                    contentDescription = stringResource(R.string.more_options),
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            }
                                            DropdownMenu(
                                                expanded = rowMenuTemplateId == template.id,
                                                onDismissRequest = { rowMenuTemplateId = null },
                                            ) {
                                                DropdownMenuItem(
                                                    text = { Text(stringResource(R.string.distill_exchange_template_export)) },
                                                    onClick = {
                                                        rowMenuTemplateId = null
                                                        onExportTemplate(template)
                                                    },
                                                )
                                                DropdownMenuItem(
                                                    text = { Text(stringResource(R.string.distill_template_duplicate)) },
                                                    enabled = !templateSaving,
                                                    onClick = {
                                                        rowMenuTemplateId = null
                                                        duplicateAndOpen(template)
                                                    },
                                                )
                                            }
                                        }
                                    } else {
                                        Icon(
                                            HugeIcons.ArrowRight01,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                DistillSettingsSection.TEMPLATE_EDITOR -> {
                    val current = editingTemplate
                    val workCopy = currentEditorWorkCopy
                    if (current != null && workCopy != null) {
                        val editorScrollState = templateScrollStates.getOrPut(current.id) { ScrollState(0) }
                        TemplateEditorContent(
                            template = current,
                            sessionState = workCopy,
                            onSessionStateChange = { updated -> templateWorkCopies[current.id] = updated },
                            builtIns = builtIns,
                            isDefault = current.id == state.config.defaultTemplateId,
                            saving = templateSaving,
                            conflict = templateConflicts[current.id],
                            onSave = { draft, base, forceOverwrite ->
                                if (templateSaving) return@TemplateEditorContent
                                templateSaving = true
                                scope.launch {
                                    try {
                                        val request = DistillTemplateSaveRequest(
                                            template = draft,
                                            baseRevision = base.revision,
                                            baseTemplate = base,
                                            forceOverwrite = forceOverwrite,
                                        )
                                        when (val result = onSaveTemplate(request)) {
                                            is DistillTemplateSaveResult.Saved -> {
                                                templateConflicts.remove(current.id)
                                                val latest = templateWorkCopies[current.id]
                                                if (latest != null && latest.draft != draft) {
                                                    // Typed on while saving: keep editing on top of the saved version.
                                                    templateWorkCopies[current.id] = latest.copy(
                                                        baseSnapshot = result.template,
                                                        draft = latest.draft.copy(
                                                            revision = result.template.revision,
                                                            createdAt = result.template.createdAt,
                                                            updatedAt = result.template.updatedAt,
                                                        ),
                                                    )
                                                } else {
                                                    templateWorkCopies.remove(current.id)
                                                    templateScrollStates.remove(current.id)
                                                    if (editingTemplateId == current.id) {
                                                        editingTemplateId = null
                                                        activeSection = DistillSettingsSection.TEMPLATES
                                                    }
                                                }
                                                onShowMessage(savedToast, false, null, null)
                                            }
                                            is DistillTemplateSaveResult.Conflict -> {
                                                templateConflicts[current.id] = result
                                            }
                                            is DistillTemplateSaveResult.BuiltInReadOnly -> {
                                                onShowMessage(saveFailedToast, true, null, null)
                                            }
                                        }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        onShowMessage(saveFailedToast, true, null, null)
                                    } finally {
                                        templateSaving = false
                                    }
                                }
                            },
                            onDuplicate = { duplicated ->
                                if (templateSaving) return@TemplateEditorContent
                                templateSaving = true
                                scope.launch {
                                    try {
                                        when (
                                            val result = onSaveTemplate(
                                                DistillTemplateSaveRequest(template = duplicated, baseRevision = null),
                                            )
                                        ) {
                                            is DistillTemplateSaveResult.Saved -> {
                                                templateConflicts.remove(result.template.id)
                                                templateWorkCopies[result.template.id] =
                                                    TemplateEditorSessionState.initial(result.template)
                                                openTemplateEditor(result.template)
                                                onShowMessage(savedToast, false, null, null)
                                            }
                                            is DistillTemplateSaveResult.Conflict -> {
                                                templateConflicts[result.currentTemplate.id] = result
                                            }
                                            is DistillTemplateSaveResult.BuiltInReadOnly -> {
                                                onShowMessage(saveFailedToast, true, null, null)
                                            }
                                        }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        onShowMessage(saveFailedToast, true, null, null)
                                    } finally {
                                        templateSaving = false
                                    }
                                }
                            },
                            onDelete = { toDelete ->
                                if (templateSaving) return@TemplateEditorContent
                                templateSaving = true
                                scope.launch {
                                    try {
                                        val deleted = onDeleteTemplate(toDelete.id)
                                        if (deleted) {
                                            val openBase = editingTemplateOpenConfig
                                            templateWorkCopies.remove(toDelete.id)
                                            templateScrollStates.remove(toDelete.id)
                                            templateConflicts.remove(toDelete.id)
                                            editingTemplateId = null
                                            activeSection = DistillSettingsSection.TEMPLATES
                                            if (openBase.defaultTemplateId == toDelete.id ||
                                                latestStateConfig.defaultTemplateId == toDelete.id
                                            ) {
                                                val fallbackBase = openBase.copy(defaultTemplateId = toDelete.id)
                                                val fallbackPatch = DistillConfigPatch(
                                                    defaultTemplateId = DistillTemplate.BUILTIN_BRIEF_ID,
                                                )
                                                configSaveMutex.withLock {
                                                    when (val res = latestOnSaveConfig(fallbackBase, fallbackPatch)) {
                                                        is DistillConfigUpdateResult.Applied -> {
                                                            recordOwnConfirmedFields(
                                                                res.config,
                                                                fallbackPatch,
                                                                appliedFields = null,
                                                            )
                                                        }
                                                        is DistillConfigUpdateResult.PartialConflict -> {
                                                            // Another client already pointed defaultTemplateId elsewhere; preserve it.
                                                        }
                                                        null -> Unit
                                                    }
                                                }
                                            }
                                            onShowMessage(
                                                context.getString(R.string.distill_deleted_toast, toDelete.name),
                                                false,
                                                undoLabel,
                                            ) {
                                                scope.launch {
                                                    onRestoreDeletedTemplate(toDelete.id)
                                                }
                                            }
                                        } else {
                                            onShowMessage(saveFailedToast, true, null, null)
                                        }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        onShowMessage(saveFailedToast, true, null, null)
                                    } finally {
                                        templateSaving = false
                                    }
                                }
                            },
                            onSetDefault = { templateId ->
                                val base = editingTemplateOpenConfig
                                persistConfigPatch(
                                    base = base,
                                    patch = DistillConfigPatch(defaultTemplateId = templateId),
                                    showSavedToast = true,
                                    onApplied = { saved ->
                                        editingTemplateOpenConfig = editingTemplateOpenConfig.copy(
                                            defaultTemplateId = saved.defaultTemplateId,
                                            revision = saved.revision,
                                        )
                                    },
                                )
                            },
                            onClearConflict = { templateConflicts.remove(current.id) },
                            onCopyText = onCopyText,
                            onDismiss = ::handleBack,
                            editorScrollState = editorScrollState,
                            showHeader = false,
                            onExport = onExportTemplate,
                            onShowHint = { msg -> onShowMessage(msg, false, null, null) },
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(contentPadding)
                                .consumeWindowInsets(contentPadding)
                                .imePadding()
                                .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                        )
                    }
                }

                DistillSettingsSection.HABIT_REFERENCE -> {
                    if (habitService != null) {
                        DistillHabitSettingsContent(
                            config = state.config,
                            settings = settings,
                            habitService = habitService,
                            onCopyText = onCopyText,
                            onShowMessage = onShowMessage,
                            onOpenProviders = onOpenProviders,
                            pendingDeleteKey = habitPendingDeleteKey,
                            onPendingDeleteKeyChange = { habitPendingDeleteKey = it },
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(contentPadding)
                                .consumeWindowInsets(contentPadding)
                                .imePadding()
                                .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                        )
                    }
                }

                DistillSettingsSection.DEFAULT_FORMAT_PREVIEW -> {
                    TemplateDualPreviewContent(
                        template = defaultTemplate,
                        builtIns = builtIns,
                        sourceText = "",
                        outputFormatOverride = formatDraft,
                        onCopyText = onCopyText,
                        initialTab = DistillPreviewTab.TO_ASSISTANT,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(contentPadding)
                            .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsGroupTitle(
    text: String,
    topPadding: Dp = 0.dp,
) {
    Text(
        text = text,
        fontSize = 14.5.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(top = topPadding, bottom = 6.dp),
    )
}

package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.distill.DistillBuiltInTemplates
import me.rerere.rikkihub.data.distill.DistillConfig
import me.rerere.rikkihub.data.distill.DistillConfigPatch
import me.rerere.rikkihub.data.distill.DistillConfigUpdateResult
import me.rerere.rikkihub.data.distill.DistillFieldConflict
import me.rerere.rikkihub.data.distill.DistillHabitService
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillOutputFormat
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTemplateSaveRequest
import me.rerere.rikkihub.data.distill.DistillTemplateSaveResult
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.utils.plus

private data class ConfigConflictState(
    val base: DistillConfig,
    val patch: DistillConfigPatch,
    val latest: DistillConfig,
    val conflicts: List<DistillFieldConflict> = emptyList(),
)

/**
 * Full settings & template management screen mounted at `Screen.SettingDistill`
 * (`设置 → 写作 → 提炼`, also enterable from the Source tab while preserving unsaved input).
 *
 * Manages:
 * - Default extraction model, thinking effort, and streaming preference (`DistillConfig.defaultModel`).
 * - Read-only built-in baselines (`简洁版` / `详细版`) and editable custom user templates.
 * - Default output format (`DistillConfig.defaultOutputFormat`) with live local assistant preview.
 *
 * Every config edit submits `(base, patch)` carrying only the edited field(s) and inspects the
 * returned [DistillConfigUpdateResult] directly so unrelated concurrent changes merge cleanly and
 * same-field conflicts surface both sides without ever impersonating another field's latest value
 * as an original baseline.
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

    var editingTemplateId by remember { mutableStateOf<String?>(null) }
    var editingTemplateOpenConfig by remember { mutableStateOf(state.config) }
    var templateSaving by remember { mutableStateOf(false) }
    var templateConflict by remember { mutableStateOf<DistillTemplateSaveResult.Conflict?>(null) }
    var showDefaultFormatPreview by remember { mutableStateOf(false) }
    var defaultFormatExpanded by remember { mutableStateOf(false) }
    var showHabitReferenceSheet by remember { mutableStateOf(false) }
    var configConflict by remember { mutableStateOf<ConfigConflictState?>(null) }
    var topMenuExpanded by remember { mutableStateOf(false) }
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
    val editingTemplate = remember(editingTemplateId, allTemplates) {
        editingTemplateId?.let { id -> allTemplates.firstOrNull { it.id == id } }
    }
    val defaultTemplate = remember(state.config.defaultTemplateId, allTemplates, builtIns) {
        allTemplates.firstOrNull { it.id == state.config.defaultTemplateId } ?: builtIns.brief
    }

    val savedToast = stringResource(R.string.distill_saved)
    val saveFailedToast = stringResource(R.string.distill_save_failed)
    val undoLabel = stringResource(R.string.distill_undo)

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
                        templateConflict = null
                        editingTemplateOpenConfig = latestStateConfig
                        editingTemplateId = result.template.id
                        onShowMessage(savedToast, false, null, null)
                    }
                    is DistillTemplateSaveResult.Conflict -> {
                        templateConflict = result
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

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            AppTopBar(
                title = { Text(stringResource(R.string.distill_settings_title)) },
                navigationIcon = { BackButton(onClick = onBack) },
                actions = {
                    TextButton(
                        onClick = onOpenLibrary,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("distill_settings_open_library_top"),
                    ) {
                        Icon(HugeIcons.BookOpen01, null, modifier = Modifier.size(16.dp))
                        Text(
                            text = stringResource(R.string.distill_library_title),
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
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
                },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { contentPadding ->
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = contentPadding + PaddingValues(AppSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                configConflict?.let { conflict ->
                    item("config_conflict") {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                            modifier = Modifier
                                .padding(horizontal = AppSpacing.xxs)
                                .testTag("distill_settings_config_conflict"),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_conflict_title),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.error,
                                )
                                Text(
                                    text = stringResource(R.string.distill_conflict_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    CliChoiceChip(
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
                                    CliChoiceChip(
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

                // 1. Default Model, Effort & Streaming
                item("default_model") {
                    CardGroup(
                        modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                        title = { Text(stringResource(R.string.distill_settings_section_model)) },
                    ) {
                        formItem {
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

                // 1b. Model Habit Reference (optional screening reference for distillation)
                if (habitService != null) {
                    item("habit_reference") {
                        DistillHabitSettingsCard(
                            config = state.config,
                            settings = settings,
                            habitService = habitService,
                            onOpenSheet = { showHabitReferenceSheet = true },
                            onShowMessage = onShowMessage,
                            modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                        )
                    }
                }

                // 2. Templates (Built-in read-only baselines + editable user templates)
                item("templates") {
                    CardGroup(
                        modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                        title = { Text(stringResource(R.string.distill_settings_section_templates)) },
                    ) {
                        formItem {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = stringResource(R.string.distill_template_unaffected_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    CliChoiceChip(
                                        label = stringResource(R.string.distill_template_new_from_brief),
                                        selected = false,
                                        enabled = !templateSaving,
                                        onClick = { duplicateAndOpen(builtIns.brief) },
                                        modifier = Modifier.testTag("distill_settings_new_from_brief"),
                                    )
                                    CliChoiceChip(
                                        label = stringResource(R.string.distill_template_new_from_detailed),
                                        selected = false,
                                        enabled = !templateSaving,
                                        onClick = { duplicateAndOpen(builtIns.detailed) },
                                        modifier = Modifier.testTag("distill_settings_new_from_detailed"),
                                    )
                                    CliChoiceChip(
                                        label = stringResource(R.string.distill_template_new_from_professional),
                                        selected = false,
                                        enabled = !templateSaving,
                                        onClick = { duplicateAndOpen(builtIns.professional) },
                                        modifier = Modifier.testTag("distill_settings_new_from_professional"),
                                    )
                                }
                            }
                        }

                        allTemplates.forEach { template ->
                            val isDefault = template.id == state.config.defaultTemplateId
                            item(
                                onClick = {
                                    templateConflict = null
                                    editingTemplateOpenConfig = state.config
                                    editingTemplateId = template.id
                                },
                                modifier = Modifier.testTag("distill_settings_template_${template.id}"),
                                headlineContent = {
                                    val displayName = when (template.id) {
                                        DistillTemplate.BUILTIN_BRIEF_ID -> stringResource(R.string.distill_template_brief)
                                        DistillTemplate.BUILTIN_DETAILED_ID -> stringResource(R.string.distill_template_detailed)
                                        DistillTemplate.BUILTIN_PROFESSIONAL_ID -> stringResource(R.string.distill_template_professional)
                                        else -> template.name
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = displayName,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        Surface(
                                            shape = MaterialTheme.shapes.extraSmall,
                                            color = if (template.builtIn) {
                                                MaterialTheme.colorScheme.surfaceContainerHigh
                                            } else {
                                                MaterialTheme.colorScheme.secondaryContainer
                                            },
                                        ) {
                                            Text(
                                                text = stringResource(
                                                    if (template.builtIn) R.string.distill_template_builtin_badge
                                                    else R.string.distill_template_custom_badge,
                                                ),
                                                style = MaterialTheme.typography.labelSmall,
                                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                            )
                                        }
                                    }
                                },
                                supportingContent = {
                                    Text(
                                        text = template.blocks.filter { it.enabled }.joinToString(" · ") { it.title },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                trailingContent = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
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
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.distill_template_set_default),
                                                    style = MaterialTheme.typography.labelSmall,
                                                )
                                            }
                                        }
                                        if (onExportTemplate != null) {
                                            Box {
                                                IconButton(
                                                    onClick = { rowMenuTemplateId = template.id },
                                                    modifier = Modifier
                                                        .size(28.dp)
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
                                                modifier = Modifier.size(15.dp),
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                }

                // 3. Default Output Format
                item("default_format") {
                    CardGroup(
                        modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                        title = { Text(stringResource(R.string.distill_settings_section_default_format)) },
                    ) {
                        item(
                            onClick = { defaultFormatExpanded = !defaultFormatExpanded },
                            modifier = Modifier.testTag("distill_settings_toggle_default_format"),
                            headlineContent = {
                                Text(distillFormatCompactSummary(state.config.defaultOutputFormat))
                            },
                            supportingContent = {
                                Text(stringResource(R.string.distill_format_distinction_note))
                            },
                            trailingContent = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    TextButton(
                                        onClick = { showDefaultFormatPreview = true },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.testTag("distill_settings_preview_format"),
                                    ) {
                                        Icon(HugeIcons.Eye, null, modifier = Modifier.size(15.dp))
                                        Text(
                                            text = stringResource(R.string.distill_preview_title),
                                            style = MaterialTheme.typography.labelSmall,
                                            modifier = Modifier.padding(start = 3.dp),
                                        )
                                    }
                                }
                            },
                        )
                        if (defaultFormatExpanded) {
                            formItem {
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
                                )
                            }
                        }
                    }
                }

                // 4. Open Style Library shortcut
                item("library_link") {
                    CardGroup(modifier = Modifier.padding(horizontal = AppSpacing.xxs)) {
                        item(
                            onClick = onOpenLibrary,
                            headlineContent = { Text(stringResource(R.string.distill_library_title)) },
                            trailingContent = {
                                Icon(HugeIcons.ArrowRight01, null, modifier = Modifier.size(16.dp))
                            },
                        )
                    }
                }
            }
        }
    }

    editingTemplate?.let { current ->
        TemplateEditorSheet(
            template = current,
            builtIns = builtIns,
            isDefault = current.id == state.config.defaultTemplateId,
            saving = templateSaving,
            conflict = templateConflict,
            onSave = { draft, base, forceOverwrite ->
                if (templateSaving) return@TemplateEditorSheet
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
                                templateConflict = null
                                editingTemplateId = null
                                onShowMessage(savedToast, false, null, null)
                            }
                            is DistillTemplateSaveResult.Conflict -> {
                                templateConflict = result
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
                if (templateSaving) return@TemplateEditorSheet
                templateSaving = true
                scope.launch {
                    try {
                        when (val result = onSaveTemplate(DistillTemplateSaveRequest(template = duplicated, baseRevision = null))) {
                            is DistillTemplateSaveResult.Saved -> {
                                templateConflict = null
                                editingTemplateId = result.template.id
                                onShowMessage(savedToast, false, null, null)
                            }
                            is DistillTemplateSaveResult.Conflict -> {
                                templateConflict = result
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
                if (templateSaving) return@TemplateEditorSheet
                templateSaving = true
                scope.launch {
                    try {
                        val deleted = onDeleteTemplate(toDelete.id)
                        if (deleted) {
                            val openBase = editingTemplateOpenConfig
                            editingTemplateId = null
                            templateConflict = null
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
                                            recordOwnConfirmedFields(res.config, fallbackPatch, appliedFields = null)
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
            onClearConflict = { templateConflict = null },
            onCopyText = onCopyText,
            onExport = onExportTemplate?.let { export ->
                { tpl ->
                    templateConflict = null
                    editingTemplateId = null
                    export(tpl)
                }
            },
            onDismiss = {
                templateConflict = null
                editingTemplateId = null
            },
        )
    }

    if (showDefaultFormatPreview) {
        TemplateDualPreviewSheet(
            template = defaultTemplate,
            builtIns = builtIns,
            sourceText = "",
            outputFormatOverride = formatDraft,
            onCopyText = onCopyText,
            onDismiss = { showDefaultFormatPreview = false },
            initialTab = DistillPreviewTab.TO_ASSISTANT,
        )
    }

    if (showHabitReferenceSheet && habitService != null) {
        DistillHabitSettingsSheet(
            config = state.config,
            settings = settings,
            habitService = habitService,
            onCopyText = onCopyText,
            onShowMessage = onShowMessage,
            onOpenProviders = onOpenProviders,
            onDismiss = { showHabitReferenceSheet = false },
        )
    }
}

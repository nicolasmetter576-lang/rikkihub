package me.rerere.rikkihub.ui.pages.extensions.workspace

import me.rerere.rikkihub.data.datastore.acceptsSavedSelection
import me.rerere.rikkihub.ui.components.ai.selectionLabel
import me.rerere.rikkihub.ui.components.ui.AppBarAction
import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.compose.material3.LocalContentColor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.width
import me.rerere.rikkihub.ui.components.ui.FilterChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Message02
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Wrench01
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.FormItem
import me.rerere.rikkihub.ui.components.ui.FormSwitch
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.ModelType
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.SUBAGENT_MAX_FIELD_CHARS
import me.rerere.rikkihub.data.ai.tools.SUBAGENT_DEFAULT_STEPS
import me.rerere.rikkihub.data.ai.tools.SUBAGENT_WORKER_PREAMBLE
import me.rerere.rikkihub.data.ai.tools.SPECIALIST_WORKER_PREAMBLE
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability
import me.rerere.rikkihub.data.ai.tools.SpecialistCategory
import me.rerere.rikkihub.data.ai.tools.SubagentPresetGenerationConfig
import me.rerere.rikkihub.data.ai.tools.allowsWorkspaceTool
import me.rerere.rikkihub.data.ai.tools.declaredWorkspaceToolIds
import me.rerere.rikkihub.data.ai.tools.SubagentPresetModelSelection
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.ai.tools.isToolCapableChatModel
import me.rerere.rikkihub.data.ai.tools.presetModelConfigConflict
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.ai.tools.workspaceSubagentPresetTemplates
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.ui.components.ai.ModelSelector
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.theme.CustomColors
import kotlin.uuid.Uuid
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.ui.theme.formLabel

/** This augments (rather than replaces) the workspace default model/context and tool settings. */
@Composable
fun WorkspaceSubagentPresetCard(workspace: WorkspaceEntity?, vm: WorkspaceDetailVM) {
    val settings = LocalSettings.current
    val editor by vm.subagentPresetEditor.collectAsStateWithLifecycle()
    val busy by vm.subagentPresetBusy.collectAsStateWithLifecycle()
    val workspaces by vm.subagentPresetWorkspaces.collectAsStateWithLifecycle()
    val presets = remember(workspace?.subagentPresets) {
        workspace?.let { WorkspaceSubagentPresets.tryParse(it.subagentPresets)?.sortedBy { preset -> preset.sortOrder } }
    }
    val corrupt = workspace != null && presets == null
    var repair by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<WorkspaceSubagentPreset?>(null) }
    var copying by remember { mutableStateOf<WorkspaceSubagentPreset?>(null) }
    var templates by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf(false) }

    Card(modifier = Modifier.fillMaxWidth(), colors = CustomColors.cardColorsOnSurfaceContainer) {
        Column(Modifier.padding(AppSpacing.sm), verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
            Text(stringResource(R.string.subagent_library_page_local_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.subagent_library_page_local_notice), style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.workspace_subagent_preset_notice), style = MaterialTheme.typography.bodySmall)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (corrupt) {
                Text(stringResource(R.string.workspace_subagent_preset_corrupt), color = MaterialTheme.colorScheme.error)
                Button(onClick = { repair = true }, enabled = !busy, shape = MaterialTheme.shapes.medium) {
                    Text(stringResource(R.string.workspace_subagent_preset_repair))
                }
            } else if (presets != null) {
                val canCreate = !busy && presets.size < WorkspaceSubagentPresets.MAX_PRESETS
                val locals = presets.filter { it.libraryPresetId == null }
                Row {
                    TextButton(onClick = { vm.editSubagentPreset() }, enabled = canCreate) {
                        Text(stringResource(R.string.workspace_subagent_preset_create))
                    }
                    Box {
                        TextButton(onClick = { templates = true }, enabled = canCreate) {
                            Text(stringResource(R.string.workspace_subagent_preset_templates))
                        }
                        DropdownMenu(expanded = templates, onDismissRequest = { templates = false }) {
                            workspaceSubagentPresetTemplates().forEach { template ->
                                val name = workspaceSubagentPresetTemplateName(template.key)
                                DropdownMenuItem(text = { Text(name) }, onClick = {
                                    templates = false
                                    vm.createSubagentPresetFromTemplate(template.copy(name = name))
                                })
                            }
                        }
                    }
                }
                if (locals.isEmpty()) Text(stringResource(R.string.workspace_subagent_preset_empty), style = MaterialTheme.typography.bodySmall)
                if (presets.size >= WorkspaceSubagentPresets.MAX_PRESETS) {
                    Text(stringResource(R.string.workspace_subagent_preset_limit), style = MaterialTheme.typography.bodySmall)
                }
                locals.forEachIndexed { index, preset ->
                    var showMenu by remember(preset.id) { mutableStateOf(false) }
                    Column(
                        modifier = Modifier.fillMaxWidth().clickable(enabled = !busy) { vm.editSubagentPreset(preset) },
                        verticalArrangement = Arrangement.spacedBy(AppSpacing.xxs),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${preset.name} (${preset.key})",
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                stringResource(if (preset.enabled) R.string.workspace_subagent_preset_enabled else R.string.workspace_subagent_preset_disabled),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Box {
                                IconButton(onClick = { showMenu = true }, enabled = !busy) {
                                    Icon(HugeIcons.MoreVertical, stringResource(R.string.specialist_more))
                                }
                                DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.workspace_subagent_preset_clone)) },
                                        enabled = canCreate,
                                        onClick = {
                                            showMenu = false
                                            vm.cloneSubagentPreset(preset)
                                        },
                                    )
                                    for (offset in listOf(-1, 1)) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(if (offset < 0) R.string.workspace_subagent_preset_up else R.string.workspace_subagent_preset_down)) },
                                            enabled = !busy && index + offset in locals.indices,
                                            onClick = {
                                                showMenu = false
                                                vm.reorderSubagentPresets(presets, preset.id, offset)
                                            },
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.workspace_subagent_preset_copy)) },
                                        enabled = !busy && workspaces.any { it.id != workspace?.id },
                                        onClick = {
                                            showMenu = false
                                            copying = preset
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) },
                                        enabled = !busy,
                                        onClick = {
                                            showMenu = false
                                            deleting = preset
                                        },
                                    )
                                }
                            }
                        }
                        Text(preset.description, style = MaterialTheme.typography.bodySmall)
                        SpecialistAccessSummary(preset, workspace)
                        if (workspaceSubagentPresetKnownModelUnavailable(settings, preset, workspace)) {
                            val reference = if (preset.modelSelection == SubagentPresetModelSelection.FIXED)
                                preset.modelId else workspace?.subagentModelId
                            Text(stringResource(R.string.workspace_subagent_preset_model_unavailable, reference.orEmpty()),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                TextButton(onClick = { preview = true }) {
                    Text(stringResource(R.string.workspace_subagent_preset_catalogue))
                }
            }
        }
    }
    if (repair) {
        WorkspaceSubagentPresetConfirmation(
            title = stringResource(R.string.workspace_subagent_preset_repair),
            message = stringResource(R.string.workspace_subagent_preset_repair_confirm),
            onDismiss = { repair = false },
            onConfirm = { repair = false; vm.resetSubagentPresets() },
        )
    }
    deleting?.let { preset ->
        WorkspaceSubagentPresetConfirmation(
            title = stringResource(R.string.common_delete),
            message = stringResource(R.string.workspace_subagent_preset_delete_confirm, preset.name),
            onDismiss = { deleting = null },
            onConfirm = { deleting = null; vm.deleteSubagentPreset(preset) },
        )
    }
    copying?.let { preset ->
        AlertDialog(
            onDismissRequest = { copying = null },
            title = { Text(stringResource(R.string.workspace_subagent_preset_copy)) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.workspace_subagent_preset_copy_notice))
                    workspaces.filter { it.id != workspace?.id }.forEach { target ->
                        val targetPresets = WorkspaceSubagentPresets.tryParse(target.subagentPresets)
                        TextButton(
                            onClick = { copying = null; vm.copySubagentPreset(preset, target.id) },
                            enabled = !busy && targetPresets != null && targetPresets.size < WorkspaceSubagentPresets.MAX_PRESETS,
                        ) { Text(target.name) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { copying = null }) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
    if (preview && presets != null) {
        AlertDialog(
            onDismissRequest = { preview = false },
            title = { Text(stringResource(R.string.workspace_subagent_preset_catalogue)) },
            text = {
                SelectionContainer {
                    Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                        Text(stringResource(R.string.workspace_subagent_preset_preview_notice))
                        Text(workspaceSubagentPresetCataloguePreview(presets.filterNot {
                            workspaceSubagentPresetKnownModelUnavailable(settings, it, workspace)
                        }))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { preview = false }) { Text(stringResource(R.string.common_confirm)) } },
        )
    }
    editor.draft?.let { draft ->
        val targetWorkspace = if (draft.workspaceId == null) workspace else
            workspaces.firstOrNull { it.id == draft.workspaceId }
        val targetPresets = if (draft.workspaceId == null) presets else
            targetWorkspace?.let { WorkspaceSubagentPresets.tryParse(it.subagentPresets) }
        WorkspaceSubagentPresetEditor(
            draft = draft, conflict = editor.conflict, busy = busy, corrupt = targetPresets == null,
            workspace = targetWorkspace, presets = targetPresets,
            onChange = vm::updateSubagentPresetDraft,
            onSave = vm::saveSubagentPreset,
            onDismiss = vm::dismissSubagentPresetEditor,
        )
    }
}

@Composable
internal fun WorkspaceSubagentPresetEditor(
    draft: WorkspaceSubagentPresetDraft,
    conflict: Boolean,
    busy: Boolean,
    corrupt: Boolean,
    workspace: WorkspaceEntity?,
    presets: List<WorkspaceSubagentPreset>?,
    onChange: ((WorkspaceSubagentPresetDraft) -> WorkspaceSubagentPresetDraft) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
    global: Boolean = false,
    saveBlocked: Boolean = false,
    hasChanges: Boolean = false,
    extraContent: @Composable () -> Unit = {},
) {
    val settings = LocalSettings.current
    val preset = draft.preset
    val error = draft.validationError()
    val duplicateKey = presets?.any { it.id != preset.id && it.key == preset.key.trim() } == true
    var preview by remember(preset.id) { mutableStateOf(false) }
    val systemRole = preset.builtinKind != null
    var advanced by remember(preset.id) {
        mutableStateOf(preset.generationConfig != SubagentPresetGenerationConfig() ||
            preset.maxSteps != SUBAGENT_DEFAULT_STEPS)
    }
    val reference = when (preset.modelSelection) {
        SubagentPresetModelSelection.PARENT -> null
        SubagentPresetModelSelection.WORKSPACE_DEFAULT -> workspace?.subagentModelId
        SubagentPresetModelSelection.FIXED -> preset.modelId
    }
    val selectedId = reference?.let { runCatching { Uuid.parse(it) }.getOrNull() }
    val selectedModel = settings.findModelById(selectedId)
    val candidate = if (error == null) runCatching { draft.toPreset() }.getOrDefault(preset) else preset
    val modelAvailable = selectedModel != null && !workspaceSubagentPresetKnownModelUnavailable(settings, candidate, workspace)
    val modelPreview = when {
        preset.modelSelection == SubagentPresetModelSelection.PARENT ||
            (preset.modelSelection == SubagentPresetModelSelection.WORKSPACE_DEFAULT && reference == null) ->
            stringResource(R.string.workspace_subagent_preset_runtime_model)
        modelAvailable -> selectedModel?.selectionLabel(settings.providers, preset.cliEffort).orEmpty()
        else -> stringResource(R.string.workspace_subagent_preset_model_unavailable, reference.orEmpty())
    }
    val canSave = !busy && !conflict && !corrupt && !saveBlocked && error == null && !duplicateKey
    val basicFields: @Composable () -> Unit = {
        WorkspaceSubagentPresetTextField(
            value = preset.key, label = R.string.workspace_subagent_preset_key,
            limit = WorkspaceSubagentPresets.MAX_KEY_CHARS, enabled = !busy && draft.expectedVersion == null,
            onChange = { value -> onChange { it.copy(preset = it.preset.copy(key = value)) } },
        )
        if (draft.workspaceId != null) {
            Text(stringResource(R.string.workspace_subagent_preset_copy_target, workspace?.name.orEmpty()),
                style = MaterialTheme.typography.titleSmall)
        }
        WorkspaceSubagentPresetTextField(
            value = preset.name, label = R.string.workspace_subagent_preset_name,
            limit = WorkspaceSubagentPresets.MAX_NAME_CHARS, enabled = !busy && !systemRole,
            onChange = { value -> onChange { it.copy(preset = it.preset.copy(name = value)) } },
        )
        WorkspaceSubagentPresetTextField(
            value = preset.description, label = R.string.workspace_subagent_preset_description,
            limit = WorkspaceSubagentPresets.MAX_DESCRIPTION_CHARS, enabled = !busy && !systemRole, multiline = true,
            onChange = { value -> onChange { it.copy(preset = it.preset.copy(description = value)) } },
        )
        if (systemRole) {
            Text(stringResource(R.string.specialist_system_notice), style = MaterialTheme.typography.bodySmall)
        } else {
            WorkspaceSubagentPresetChoice(
                label = stringResource(R.string.specialist_group), selected = preset.category,
                choices = SpecialistCategory.entries, enabled = !busy,
                choiceLabel = { specialistCategoryName(it) },
                onSelect = { category -> onChange { it.copy(preset = it.preset.copy(category = category)) } },
            )
        }
    }
    val permissionFields: @Composable () -> Unit = {
        SpecialistPermissions(preset, global, busy) { capabilities ->
            onChange { it.copy(preset = it.preset.copy(capabilities = capabilities, legacyWorkspaceAccess = false)) }
        }
        if (workspace != null) SpecialistAccessSummary(preset, workspace)
        FormSwitch(stringResource(R.string.workspace_subagent_preset_accept_context), preset.acceptContext, !busy) { value ->
            onChange { it.copy(preset = it.preset.copy(acceptContext = value)) }
        }
        if (preset.acceptContext && workspace?.subagentAllowContext == false) {
            Text(stringResource(R.string.workspace_subagent_preset_context_blocked), style = MaterialTheme.typography.bodySmall)
        }
    }
    val modelFields: @Composable () -> Unit = {
        WorkspaceSubagentPresetChoice(
            label = stringResource(R.string.workspace_subagent_preset_model),
            selected = preset.modelSelection,
            choices = SubagentPresetModelSelection.entries,
            enabled = !busy,
            choiceLabel = { workspaceSubagentPresetModelSelectionLabel(it) },
            onSelect = { selection -> onChange { it.copy(preset = it.preset.copy(
                modelSelection = selection,
                modelId = it.preset.modelId.takeIf { selection == SubagentPresetModelSelection.FIXED },
                cliEffort = it.preset.cliEffort.takeIf { selection == SubagentPresetModelSelection.FIXED },
            )) } },
        )
        if (preset.modelSelection == SubagentPresetModelSelection.FIXED) {
            ModelSelector(
                modelId = selectedId, providers = settings.providers, type = ModelType.CHAT,
                modelFilter = { model, _ -> !systemRole || isToolCapableChatModel(model) },
                currentCliEffort = preset.cliEffort,
                onSelectWithEffort = { model, effort ->
                    onChange { it.copy(preset = it.preset.copy(modelId = model.id.toString(), cliEffort = effort)) }
                },
            )
        }
        Text(modelPreview, style = MaterialTheme.typography.bodySmall,
            color = if (reference != null && !modelAvailable) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        if (selectedModel != null && !isToolCapableChatModel(selectedModel)) {
            Text(stringResource(R.string.specialist_text_model), style = MaterialTheme.typography.bodySmall)
        }
        if (!systemRole) {
            TextButton(onClick = { advanced = !advanced }) {
                Text(stringResource(if (advanced) R.string.specialist_collapse else R.string.specialist_advanced))
            }
        }
        if (!systemRole && (advanced || error in setOf(
                WorkspaceSubagentPresetDraftError.TEMPERATURE, WorkspaceSubagentPresetDraftError.TOP_P,
                WorkspaceSubagentPresetDraftError.MAX_TOKENS, WorkspaceSubagentPresetDraftError.MAX_STEPS,
            ))) {
            Text(stringResource(R.string.workspace_subagent_preset_generation_notice), style = MaterialTheme.typography.bodySmall)
            WorkspaceSubagentPresetNumberField(draft.temperature, R.string.workspace_subagent_preset_temperature, !busy,
                onChange = { value -> onChange { it.copy(temperature = value) } })
            WorkspaceSubagentPresetNumberField(draft.topP, R.string.workspace_subagent_preset_top_p, !busy,
                onChange = { value -> onChange { it.copy(topP = value) } })
            WorkspaceSubagentPresetNumberField(draft.maxTokens, R.string.workspace_subagent_preset_max_tokens, !busy,
                onChange = { value -> onChange { it.copy(maxTokens = value) } })
            WorkspaceSubagentPresetChoice(
                label = stringResource(R.string.workspace_subagent_preset_reasoning),
                selected = preset.generationConfig.reasoningLevel, choices = ReasoningLevel.entries, enabled = !busy,
                choiceLabel = { workspaceSubagentPresetReasoningLabel(it) },
                onSelect = { level -> onChange { it.copy(preset = it.preset.copy(
                    generationConfig = it.preset.generationConfig.copy(reasoningLevel = level),
                )) } },
            )
            WorkspaceSubagentPresetNumberField(draft.maxSteps, R.string.workspace_subagent_preset_max_steps, !busy,
                onChange = { value -> onChange { it.copy(maxSteps = value) } })
        }
    }
    val promptField: @Composable () -> Unit = {
        SpecialistPromptEditor(preset, !busy) { updated -> onChange { it.copy(preset = updated) } }
    }
    val overview: @Composable () -> Unit = {
        FormSwitch(stringResource(if (global) R.string.subagent_library_page_global_enabled else R.string.workspace_subagent_preset_enabled), preset.enabled, !busy) { value ->
            onChange { it.copy(preset = it.preset.copy(enabled = value)) }
        }
        if (conflict) Text(stringResource(if (global) R.string.subagent_library_page_conflict else R.string.workspace_subagent_preset_conflict), color = MaterialTheme.colorScheme.error)
        if (corrupt) Text(stringResource(if (global) R.string.subagent_library_page_corrupt else R.string.workspace_subagent_preset_corrupt), color = MaterialTheme.colorScheme.error)
        if (error != null) Text(stringResource(workspaceSubagentPresetDraftErrorResource(error)), color = MaterialTheme.colorScheme.error)
        if (duplicateKey) Text(stringResource(R.string.workspace_subagent_preset_duplicate_key), color = MaterialTheme.colorScheme.error)
        extraContent()
        TextButton(onClick = { preview = !preview }) { Text(stringResource(R.string.workspace_subagent_preset_preview)) }
        if (preview) {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(if (global) R.string.subagent_library_page_preview_notice else R.string.workspace_subagent_preset_preview_notice))
                    Text(stringResource(if (global) R.string.subagent_library_page_title else R.string.workspace_subagent_preset_catalogue), style = MaterialTheme.typography.titleSmall)
                    Text(workspaceSubagentPresetCataloguePreview(
                        (if (global) listOf(preset) else presets.orEmpty().filter { it.id != preset.id } + preset).filterNot {
                            workspaceSubagentPresetKnownModelUnavailable(settings, it, workspace)
                        },
                    ))
                    Text(stringResource(R.string.workspace_subagent_preset_worker_preview), style = MaterialTheme.typography.titleSmall)
                    val preamble = if (workspace != null && SpecialistCapability.WORKSPACE_READ in preset.capabilities)
                        SUBAGENT_WORKER_PREAMBLE else SPECIALIST_WORKER_PREAMBLE
                    Text(if (systemRole) preset.systemPrompt else preamble + "\n\n" + preset.systemPrompt)
                    Text(modelPreview)
                }
            }
        }
    }
    if (!global) {
        ModalBottomSheet(
            onDismissRequest = { if (!busy) onDismiss() },
            sheetGesturesEnabled = !busy,
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
        ) {
            Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = AppSpacing.sm)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.workspace_subagent_preset_edit),
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.compactSheetTitle,
                    )
                    TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.common_cancel)) }
                    TextButton(onClick = onSave, enabled = canSave) { Text(stringResource(R.string.common_save)) }
                }
                Column(
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = AppSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
                ) {
                    Text(stringResource(R.string.workspace_subagent_preset_explicit_save), style = MaterialTheme.typography.bodySmall)
                    basicFields()
                    permissionFields()
                    promptField()
                    modelFields()
                    overview()
                }
            }
        }
        return
    }

    var page by rememberSaveable(preset.id) { mutableStateOf<SpecialistPage?>(null) }
    var discard by remember { mutableStateOf(false) }
    val back = {
        when {
            page != null -> page = null
            hasChanges -> discard = true
            else -> onDismiss()
        }
    }
    BackHandler { if (!busy) back() }
    Scaffold(
        topBar = {
            AppTopBar(
                expandedHeight = AppTopBarHeight,
                title = {
                    Column {
                        Text(page?.let { stringResource(it.title) } ?: preset.name.ifBlank { stringResource(R.string.specialist_new) },
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (page == null && hasChanges) {
                            Text(stringResource(R.string.specialist_unsaved), style = MaterialTheme.typography.labelMedium,
                                color = LocalContentColor.current.copy(alpha = .82f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                },
                navigationIcon = { BackButton { if (!busy) back() } },
                actions = {
                    if (page == null) {
                        AppBarAction(onClick = onSave, enabled = canSave) {
                            Text(stringResource(R.string.common_save))
                        }
                    }
                },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { padding ->
        key(page) {
            Column(Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState()).padding(AppSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                when (page) {
                    SpecialistPage.BASIC -> basicFields()
                    SpecialistPage.PROMPT -> promptField()
                    SpecialistPage.PERMISSIONS -> permissionFields()
                    SpecialistPage.MODEL -> modelFields()
                    null -> {
                        Text(preset.description.ifBlank { stringResource(R.string.workspace_subagent_preset_explicit_save) },
                            style = MaterialTheme.typography.bodyMedium)
                        if (systemRole) Text(preset.key + " · " + stringResource(R.string.specialist_system_notice), style = MaterialTheme.typography.bodySmall)
                        CardGroup {
                            for (entry in SpecialistPage.entries) {
                                if (systemRole && (entry == SpecialistPage.BASIC || entry == SpecialistPage.PERMISSIONS)) continue
                                item(
                                    onClick = { page = entry },
                                    leadingContent = { Icon(when (entry) {
                                        SpecialistPage.BASIC -> HugeIcons.Settings03
                                        SpecialistPage.PROMPT -> HugeIcons.Message02
                                        SpecialistPage.PERMISSIONS -> HugeIcons.Wrench01
                                        SpecialistPage.MODEL -> HugeIcons.Brain02
                                    }, null) },
                                    headlineContent = { Text(stringResource(entry.title)) },
                                    supportingContent = {
                                        Text(when (entry) {
                                            SpecialistPage.BASIC -> preset.key + " · " + specialistCategoryName(preset.category)
                                            SpecialistPage.PROMPT -> preset.systemPrompt.ifBlank { stringResource(R.string.workspace_subagent_preset_role_prompt) }
                                            SpecialistPage.PERMISSIONS -> specialistCapabilitiesText(preset.capabilities)
                                            SpecialistPage.MODEL -> modelPreview
                                        }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    },
                                    trailingContent = { Icon(HugeIcons.ArrowRight01, null) },
                                )
                            }
                        }
                        overview()
                    }
                }
            }
        }
    }
    if (discard) WorkspaceSubagentPresetConfirmation(
        title = stringResource(R.string.workspace_device_files_discard_changes),
        message = stringResource(R.string.workspace_device_files_discard_changes_body),
        onDismiss = { discard = false }, onConfirm = onDismiss,
    )
}

private enum class SpecialistPage(val title: Int) {
    BASIC(R.string.assistant_page_tab_basic),
    PROMPT(R.string.assistant_page_system_prompt),
    PERMISSIONS(R.string.specialist_permissions),
    MODEL(R.string.workspace_subagent_preset_model),
}

@Composable
private fun SpecialistPromptEditor(
    preset: WorkspaceSubagentPreset,
    enabled: Boolean,
    onChange: (WorkspaceSubagentPreset) -> Unit,
) {
    var split by rememberSaveable(preset.id) { mutableStateOf(preset.promptSections.isNotEmpty()) }
    val original = stringResource(R.string.assistant_page_prompt_section_seed_title)
    val sections = preset.promptSections
    var deleting by remember { mutableStateOf<Int?>(null) }
    Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
        FilterChip(selected = !split, onClick = { split = false },
            label = { Text(stringResource(R.string.assistant_page_system_prompt_mode_whole)) })
        FilterChip(selected = split, enabled = enabled, onClick = {
            if (sections.isEmpty() && preset.systemPrompt.isNotEmpty()) {
                onChange(preset.withSections(listOf(WorkspaceSubagentPreset.PromptSection(original, preset.systemPrompt, true))))
            }
            split = true
        }, label = { Text(stringResource(R.string.assistant_page_system_prompt_mode_sections)) })
    }
    if (!split) {
        if (sections.isNotEmpty()) Text(stringResource(R.string.assistant_page_prompt_whole_merged_hint),
            style = MaterialTheme.typography.bodySmall)
        WorkspaceSubagentPresetTextField(
            value = preset.systemPrompt, label = R.string.workspace_subagent_preset_role_prompt,
            limit = SUBAGENT_MAX_FIELD_CHARS, enabled = enabled, multiline = true,
            onChange = { onChange(preset.withWholePrompt(it)) },
        )
        return
    }
    Text(stringResource(R.string.assistant_page_prompt_sections_desc), style = MaterialTheme.typography.bodySmall)
    fun change(edit: MutableList<WorkspaceSubagentPreset.PromptSection>.() -> Unit) {
        onChange(preset.withSections(sections.toMutableList().apply(edit)))
    }
    sections.forEachIndexed { index, section ->
        Card(Modifier.fillMaxWidth(), colors = CustomColors.cardColorsOnSurfaceContainer) {
            Column(Modifier.padding(AppSpacing.xs), verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                    OutlinedTextField(section.title, { title ->
                        change { this[index] = section.copy(title = title.take(WorkspaceSubagentPresets.MAX_NAME_CHARS)) }
                    }, Modifier.weight(1f), singleLine = true, enabled = enabled,
                        label = { Text(stringResource(R.string.assistant_page_prompt_section_title)) })
                    val label = stringResource(R.string.specialist_enabled, section.title.ifBlank {
                        stringResource(R.string.assistant_page_prompt_section_untitled)
                    })
                    Switch(section.enabled, { checked -> change { this[index] = section.copy(enabled = checked) } },
                        modifier = Modifier.semantics { contentDescription = label }, enabled = enabled)
                }
                OutlinedTextField(section.content, { content ->
                    change { this[index] = section.copy(content = content.take(SUBAGENT_MAX_FIELD_CHARS)) }
                }, Modifier.fillMaxWidth(), enabled = enabled, minLines = 2, maxLines = 8,
                    label = { Text(stringResource(R.string.assistant_page_prompt_section_content)) })
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    for (offset in listOf(-1, 1)) {
                        TextButton(enabled = enabled && index + offset in sections.indices,
                            onClick = { change { add(index + offset, removeAt(index)) } }) {
                            Text(stringResource(if (offset < 0) R.string.workspace_subagent_preset_up else R.string.workspace_subagent_preset_down))
                        }
                    }
                    TextButton(enabled = enabled, onClick = { deleting = index }) {
                        Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(enabled = enabled && sections.size < WorkspaceSubagentPresets.MAX_PROMPT_SECTIONS,
            onClick = { change { add(WorkspaceSubagentPreset.PromptSection("", "", true)) } }) {
            Text(stringResource(R.string.assistant_page_prompt_section_add))
        }
        Text("${sections.sumOf { it.content.length }}/$SUBAGENT_MAX_FIELD_CHARS", style = MaterialTheme.typography.labelSmall)
    }
    deleting?.let { index ->
        val title = sections[index].title.ifBlank { stringResource(R.string.assistant_page_prompt_section_untitled) }
        WorkspaceSubagentPresetConfirmation(
            title = stringResource(R.string.common_delete),
            message = stringResource(R.string.common_delete_confirm_message, title),
            onDismiss = { deleting = null },
            onConfirm = { deleting = null; change { removeAt(index) } },
        )
    }
}

@Composable
private fun WorkspaceSubagentPresetTextField(
    value: String, label: Int, limit: Int, enabled: Boolean,
    multiline: Boolean = false, onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value, onValueChange = { onChange(workspaceSubagentPresetBoundedText(it, limit)) },
        label = { Text(stringResource(label)) }, enabled = enabled,
        textStyle = if (multiline) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.formLabel,
        singleLine = !multiline, minLines = if (multiline) 3 else 1, maxLines = if (multiline) 8 else 1,
        supportingText = { Text("${value.length}/$limit") }, modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun WorkspaceSubagentPresetNumberField(
    value: String, label: Int, enabled: Boolean, onChange: (String) -> Unit,
) {
    val name = stringResource(label)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 280.dp * LocalDensity.current.fontScale) {
            WorkspaceSubagentPresetTextField(
                value, label, WORKSPACE_SUBAGENT_PRESET_NUMBER_CHARS, enabled, onChange = onChange,
            )
        } else {
            FormItem(
                label = { Text(name) },
                tail = {
                    OutlinedTextField(
                        value = value,
                        onValueChange = { onChange(workspaceSubagentPresetBoundedText(it, WORKSPACE_SUBAGENT_PRESET_NUMBER_CHARS)) },
                        modifier = Modifier.width(120.dp).semantics { contentDescription = name },
                        textStyle = MaterialTheme.typography.formLabel,
                        enabled = enabled,
                        singleLine = true,
                    )
                },
            )
        }
    }
}

@Composable
private fun <T> WorkspaceSubagentPresetChoice(
    label: String, selected: T, choices: List<T>, enabled: Boolean,
    choiceLabel: @Composable (T) -> String, onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled) { expanded = true },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        ) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.formLabel)
            Text(
                choiceLabel(selected),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(HugeIcons.ArrowRight01, contentDescription = null)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            choices.forEach { choice ->
                DropdownMenuItem(text = { Text(choiceLabel(choice)) }, onClick = { expanded = false; onSelect(choice) })
            }
        }
    }
}

@Composable
private fun WorkspaceSubagentPresetConfirmation(title: String, message: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(message) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.common_confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } })
}

@Composable
internal fun workspaceSubagentPresetModelSelectionLabel(selection: SubagentPresetModelSelection): String = stringResource(when (selection) {
    SubagentPresetModelSelection.WORKSPACE_DEFAULT -> R.string.workspace_subagent_preset_workspace_model
    SubagentPresetModelSelection.PARENT -> R.string.workspace_subagent_preset_parent_model
    SubagentPresetModelSelection.FIXED -> R.string.workspace_subagent_preset_fixed_model
})

@Composable
private fun workspaceSubagentPresetTemplateName(key: String): String = stringResource(when (key) {
    "explorer" -> R.string.workspace_subagent_preset_template_explorer
    "developer" -> R.string.workspace_subagent_preset_template_developer
    "reviewer" -> R.string.workspace_subagent_preset_template_reviewer
    else -> R.string.workspace_subagent_preset_template_tester
})

@Composable
internal fun workspaceSubagentPresetReasoningLabel(level: ReasoningLevel): String = stringResource(when (level) {
    ReasoningLevel.OFF -> R.string.reasoning_off
    ReasoningLevel.AUTO -> R.string.reasoning_auto
    ReasoningLevel.LOW -> R.string.reasoning_light
    ReasoningLevel.MEDIUM -> R.string.reasoning_medium
    ReasoningLevel.HIGH -> R.string.reasoning_heavy
    ReasoningLevel.XHIGH -> R.string.reasoning_xhigh
    ReasoningLevel.MAX -> R.string.reasoning_max
})

/** Unknown parent resolution is not treated as unavailable; fixed references never fall back. */
internal fun workspaceSubagentPresetKnownModelUnavailable(
    settings: Settings, preset: WorkspaceSubagentPreset, workspace: WorkspaceEntity?,
): Boolean {
    val reference = when (preset.modelSelection) {
        SubagentPresetModelSelection.PARENT -> return false
        SubagentPresetModelSelection.WORKSPACE_DEFAULT -> workspace?.subagentModelId ?: return false
        SubagentPresetModelSelection.FIXED -> preset.modelId ?: return true
    }
    val model = settings.findModelById(runCatching { Uuid.parse(reference) }.getOrNull()) ?: return true
    val requiresTools = preset.builtinKind != null || workspace?.let { declaredWorkspaceToolIds(it).any(preset::allowsWorkspaceTool) } == true
    return model.type != ModelType.CHAT || requiresTools && !isToolCapableChatModel(model) ||
        !model.findProvider(settings.providers, checkOverwrite = false).acceptsSavedSelection ||
        !model.findProvider(settings.providers).acceptsSavedSelection ||
        presetModelConfigConflict(model, preset) != null
}

fun workspaceSubagentPresetDraftErrorResource(error: WorkspaceSubagentPresetDraftError): Int = when (error) {
    WorkspaceSubagentPresetDraftError.KEY -> R.string.workspace_subagent_preset_invalid_key
    WorkspaceSubagentPresetDraftError.NAME -> R.string.workspace_subagent_preset_invalid_name
    WorkspaceSubagentPresetDraftError.DESCRIPTION -> R.string.workspace_subagent_preset_invalid_description
    WorkspaceSubagentPresetDraftError.PROMPT -> R.string.workspace_subagent_preset_invalid_prompt
    WorkspaceSubagentPresetDraftError.MODEL -> R.string.workspace_subagent_preset_invalid_model
    WorkspaceSubagentPresetDraftError.TEMPERATURE -> R.string.workspace_subagent_preset_invalid_temperature
    WorkspaceSubagentPresetDraftError.TOP_P -> R.string.workspace_subagent_preset_invalid_top_p
    WorkspaceSubagentPresetDraftError.MAX_TOKENS -> R.string.workspace_subagent_preset_invalid_max_tokens
    WorkspaceSubagentPresetDraftError.MAX_STEPS -> R.string.workspace_subagent_preset_invalid_max_steps
}

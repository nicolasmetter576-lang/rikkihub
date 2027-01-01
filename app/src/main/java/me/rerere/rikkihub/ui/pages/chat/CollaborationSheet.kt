package me.rerere.rikkihub.ui.pages.chat

import me.rerere.rikkihub.data.datastore.acceptsSavedSelection
import me.rerere.rikkihub.ui.components.ai.selectionLabel
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ModelType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.ai.tools.isToolCapableChatModel
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.board.CompanionEngine.InboxAction
import me.rerere.rikkihub.data.board.CompanionEngine.InboxResult
import me.rerere.rikkihub.data.board.CompanionPreview
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.choosesMode
import me.rerere.rikkihub.data.model.SubagentEdit
import me.rerere.rikkihub.data.model.SubagentState
import me.rerere.rikkihub.data.model.effectivePrimaryWorkspaceId
import me.rerere.rikkihub.data.repository.SubagentPresetLibraryState
import me.rerere.rikkihub.data.repository.SubagentPresetRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.components.ai.ModelListSheet
import me.rerere.rikkihub.ui.components.ai.rememberModelListState
import me.rerere.rikkihub.ui.components.ui.ChoiceButton
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkihub.ui.components.ui.FormSwitch
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.ui.theme.formLabel
import me.rerere.rikkihub.utils.writeClipboardText
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable
internal fun rememberSpecialistLibrary(): State<SubagentPresetLibraryState?> {
    val repository: SubagentPresetRepository = koinInject()
    return remember(repository) {
        repository.libraryFlow().catch { emit(SubagentPresetLibraryState(null, corrupt = true)) }
    }.collectAsStateWithLifecycle(initialValue = null)
}

internal val CollaborationMode.label: String
    get() = when (this) {
        CollaborationMode.SOLO -> "Solo"
        CollaborationMode.FUSION -> "Fusion"
        CollaborationMode.TRINE -> "Trine"
    }

private enum class Editor { SPECIALIST, POOL, INSTRUCTIONS }

private class SpecialistRepair(val reason: String, val onRepair: () -> Unit)

@Composable
private fun currentPreview(
    route: CompanionRoute,
    includeUnselected: Boolean,
    refresh: Int,
    active: Boolean = true,
): Result<CompanionPreview>? {
    val engine: CompanionEngine = koinInject()
    val workspace: WorkspaceRepository = koinInject()
    val workspaceEpochs = route.conversation.effectivePrimaryWorkspaceId(route.settings)?.let {
        workspace.runtimeGate.epochsFlow(it.toString()).collectAsStateWithLifecycle().value
    }
    val settings = LocalSettings.current
    val fusion = route.mode == CollaborationMode.FUSION
    var result by remember(route.conversation.id, route.assistant.id, fusion, includeUnselected) {
        mutableStateOf<Result<CompanionPreview>?>(null)
    }
    // The route is recreated during streaming. Only inputs that can change the directory restart this lookup,
    // while retaining the last result in place so toggling switches never collapses the sheet.
    LaunchedEffect(active, route.identity, route.legacyBoard, route.board, route.presets, workspaceEpochs, settings, includeUnselected, refresh) {
        if (!active) return@LaunchedEffect
        val target = if (includeUnselected) {
            CompanionRoute(
                route.conversation.copy(collaborationOverride = route.config.copy(enabledSpecialistIds = null)),
                route.assistant, route.board, route.presets, route.settings,
            )
        } else route
        result = try {
            Result.success(withContext(Dispatchers.IO) { engine.preview(target) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    return result
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CollaborationSheet(
    assistant: Assistant,
    library: SubagentPresetLibraryState?,
    route: CompanionRoute? = null,
    generating: Boolean = false,
    backend: CompanionEngine.StewardBackend? = null,
    focusInboxItem: String? = null,
    instructionsOnly: Boolean = false,
    sharedInboxItems: List<CompanionRoute.InboxItem>? = null,
    onOpenBoard: (() -> Unit)? = null,
    onOpenCli: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    onSave: suspend (CollaborationConfig?, CollaborationConfig, Boolean) -> Unit,
) {
    val config = route?.config ?: assistant.collaboration?.over(CollaborationConfig()) ?: CollaborationConfig()
    val explicit = if (route == null) assistant.collaboration else route.conversation.collaborationOverride
    val mode = config.mode
    val presets = library?.presets
    val specialistId = config.fusionSpecialistId ?: SubagentPresetRepository.archivistId
    val specialist = presets?.find { it.id == specialistId }
    val selected = config.enabledSpecialistIds
    val poolOptions = presets.orEmpty().filter { it.builtinKind == null }
    val enabledInLibrary = poolOptions.count { it.enabled && (selected == null || it.id in selected) }
    val legacy = route?.legacyBoard == true
    val chat: ChatService = koinInject()
    val workspaces: WorkspaceRepository = koinInject()
    val effectivePrimaryWorkspaceId = if (route != null) {
        route.conversation.effectivePrimaryWorkspaceId(route.settings)
    } else {
        assistant.workspaceId
    }
    val epochs = if (instructionsOnly) null else effectivePrimaryWorkspaceId?.let {
        workspaces.runtimeGate.epochsFlow(it.toString()).collectAsStateWithLifecycle().value
    }
    val conversationId = route?.conversation?.id
    val settings = LocalSettings.current
    var refresh by remember { mutableStateOf(0) }
    var stateResult by remember(assistant.id, conversationId, instructionsOnly) {
        mutableStateOf<Result<SubagentState>?>(null)
    }
    LaunchedEffect(instructionsOnly, assistant, conversationId, route?.identity, presets, settings, epochs, refresh) {
        if (instructionsOnly) {
            stateResult = null
            return@LaunchedEffect
        }
        stateResult = try {
            Result.success(withContext(Dispatchers.IO) { chat.subagentState(assistant.id, conversationId) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    val dispatch = stateResult?.getOrNull()
    val enabled = dispatch?.enabled == true
    val specialistsEnabled = enabled && dispatch.specialistsEnabled
    val inactiveSolo = mode == CollaborationMode.SOLO && !specialistsEnabled
    val previewActive = !inactiveSolo && (mode != CollaborationMode.SOLO || route?.dispatchEnabled == true)
    val previewResult = if (!instructionsOnly && route != null && presets != null) {
        currentPreview(route, includeUnselected = false, refresh = refresh, active = previewActive)
    } else null
    val preview = previewResult?.getOrNull()
    val reasons = preview?.unavailable.orEmpty()
    val missingFusion = mode == CollaborationMode.FUSION && (specialist?.enabled != true || specialist.builtinKind != null)
    val nav = LocalNavController.current
    val scope = rememberCoroutineScope()
    var editor by remember(instructionsOnly) { mutableStateOf(if (instructionsOnly) Editor.INSTRUCTIONS else null) }
    fun closeEditor() {
        if (instructionsOnly) onDismiss() else editor = null
    }
    var busy by remember { mutableStateOf(false) }
    var showBusyIndicator by remember { mutableStateOf(false) }
    LaunchedEffect(busy) {
        if (!busy) {
            showBusyIndicator = false
        } else {
            delay(400)
            showBusyIndicator = true
        }
    }
    var failed by remember { mutableStateOf(false) }
    val editable = !busy
    fun openEditor(target: Editor) {
        if (!busy) editor = target
    }
    fun submit(edit: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try {
                edit()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
                refresh++
            } finally {
                busy = false
            }
        }
    }
    fun save(value: CollaborationConfig?, chooseMode: Boolean = false, displayed: CollaborationConfig = config) {
        if (!chooseMode && value != null && value.changesFrom(displayed).isEmpty()) {
            closeEditor()
            return
        }
        submit {
            onSave(value, displayed, chooseMode)
            closeEditor()
        }
    }
    fun changeDispatch(edit: SubagentEdit) = submit {
        val updated = chat.editSubagents(assistant.id, conversationId, edit)
        stateResult = Result.success(updated)
        refresh++
    }
    fun open(screen: Screen) {
        if (busy) return
        onDismiss()
        nav.navigate(screen) { launchSingleTop = true }
    }
    fun repairModel() {
        if (busy) return
        if (route?.conversation?.cliSession != null && onOpenCli != null) {
            onDismiss()
            onOpenCli()
        } else open(Screen.SettingProvider)
    }
    if (!instructionsOnly) ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
        sheetGesturesEnabled = !busy,
    ) {
        Column(
            Modifier.fillMaxWidth().imePadding().padding(horizontal = AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.collab_title), Modifier.weight(1f), style = MaterialTheme.typography.compactSheetTitle)
                if (showBusyIndicator) CircularProgressIndicator(Modifier.size(20.dp))
                TextButton(onClick = { if (!busy) onDismiss() }) { Text(stringResource(R.string.collab_done)) }
            }
            Hint(stringResource(when {
                route == null -> R.string.collab_default_scope
                explicit != null -> R.string.collab_only_here
                assistant.collaboration != null -> R.string.collab_inherits
                else -> R.string.collab_auto_scope
            }))
            if (failed) Hint(stringResource(R.string.collab_save_failed), warning = true)
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = AppSpacing.md),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.xxs),
            ) {
                ModeChoices(if (route == null && !explicit.choosesMode) null else mode, editable) {
                    save(config.copy(mode = it), chooseMode = true)
                }
                Hint(stringResource(when {
                    legacy && enabled -> R.string.collab_preview_legacy
                    legacy -> R.string.collab_legacy_board
                    mode == CollaborationMode.SOLO && dispatch?.enabled == false -> R.string.collab_preview_solo_off
                    mode == CollaborationMode.SOLO -> R.string.collab_solo
                    mode == CollaborationMode.FUSION -> R.string.collab_fusion
                    else -> R.string.collab_trine
                }))
                when {
                    dispatch != null -> SubagentSwitches(dispatch, mode, legacy, route == null, editable && !generating, ::changeDispatch)
                    stateResult == null -> Hint(stringResource(R.string.collab_checking))
                    else -> RepairRow(stringResource(R.string.collab_preview_failed), editable) { refresh++ }
                }
                if (generating) Hint(stringResource(R.string.collab_after_reply))
                if (route?.board != null) {
                    val maintenanceOff = mode != CollaborationMode.FUSION && !route.maintenanceAllowed
                    when {
                        route.board.locked -> TextButton(enabled = editable, onClick = {
                            onDismiss()
                            onOpenBoard?.invoke()
                        }) {
                            Text(stringResource(R.string.collab_board_locked))
                        }
                        maintenanceOff -> RepairRow(stringResource(R.string.collab_preview_board_off), editable) {
                            open(Screen.SettingSubagentPresets(SubagentPresetRepository.boardMaintainerId))
                        }
                        "board" in reasons -> RepairRow(reasons.getValue("board"), editable) {
                            onDismiss()
                            onOpenBoard?.invoke()
                        }
                        mode != CollaborationMode.FUSION && (!enabled || legacy) -> Unit
                        mode == CollaborationMode.SOLO -> Hint(stringResource(R.string.collab_board_solo))
                        mode == CollaborationMode.FUSION -> Hint(stringResource(R.string.collab_board_fusion))
                        else -> Hint(stringResource(R.string.collab_board_trine))
                    }
                }
                val repairs = mutableListOf<SpecialistRepair>()
                when {
                    library == null -> CircularProgressIndicator(Modifier.size(22.dp))
                    presets == null -> repairs += SpecialistRepair(stringResource(R.string.collab_corrupt)) {
                        open(Screen.SettingSubagentPresets())
                    }
                    else -> {
                        if (mode == CollaborationMode.FUSION) {
                            ActionRow(
                                stringResource(R.string.collab_assistant),
                                specialist?.name ?: specialistId,
                                editable,
                            ) { openEditor(Editor.SPECIALIST) }
                        } else if (specialistsEnabled && legacy) {
                            ActionRow(
                                stringResource(R.string.collab_preview_activate),
                                stringResource(R.string.collab_preview_scope),
                                editable,
                            ) { openEditor(Editor.POOL) }
                        } else if (specialistsEnabled) {
                            ActionRow(
                                stringResource(R.string.collab_preview_scope),
                                stringResource(if (selected == null) R.string.collab_default_pool else R.string.collab_preview_manual,
                                    enabledInLibrary),
                                editable,
                            ) { openEditor(Editor.POOL) }
                        }
                        when {
                            missingFusion -> repairs += SpecialistRepair(stringResource(if (specialist?.builtinKind != null)
                                R.string.collab_preview_board_only else R.string.collab_status_role_missing)) {
                                openEditor(Editor.SPECIALIST)
                            }
                            route == null || legacy || inactiveSolo -> Unit
                            previewResult == null -> Hint(stringResource(R.string.collab_checking))
                            preview == null -> repairs += SpecialistRepair(stringResource(R.string.collab_preview_failed)) { refresh++ }
                            else -> {
                                if ((specialistsEnabled || mode == CollaborationMode.FUSION) &&
                                    "*" !in reasons && "companion" !in reasons && "agy" !in reasons && (mode == CollaborationMode.SOLO ||
                                        backend !is CompanionEngine.StewardBackend.Unavailable)
                                ) {
                                    val blocked = preview.unavailable.filterKeys { it !in previewGlobalKeys }
                                    PreviewSummary(route, preview, blocked.isNotEmpty())
                                    blocked.entries.groupBy { it.value }.forEach { (reason, rows) ->
                                        val roles = rows.mapNotNull { item -> route.presets.find { it.key == item.key } }
                                        val names = roles.joinToString { it.name }
                                        repairs += SpecialistRepair(if (names.isBlank()) reason else "$names · $reason") {
                                            val id = roles.singleOrNull()?.id
                                            if (id != null) open(Screen.SettingSubagentPresets(id))
                                            else openEditor(if (mode == CollaborationMode.FUSION) Editor.SPECIALIST else Editor.POOL)
                                        }
                                    }
                                }
                                val issue = reasons["*"] ?: reasons["workspace"] ?: reasons["main"]
                                    ?: reasons["agy"]?.takeIf { mode == CollaborationMode.SOLO }
                                issue?.let { reason ->
                                    repairs += SpecialistRepair(reason) {
                                        when {
                                            "*" in reasons -> refresh++
                                            preview.codes["workspace"] == "access" -> open(Screen.SettingSubagentPresets(specialistId))
                                            "workspace" in reasons -> open(effectivePrimaryWorkspaceId?.let { id -> Screen.WorkspaceDetail(id.toString()) }
                                                ?: Screen.AssistantBasic(assistant.id.toString()))
                                            else -> repairModel()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                val libraryButton: @Composable () -> Unit = {
                    OutlinedButton(
                        onClick = { open(Screen.SettingSubagentPresets()) },
                    ) { Text(stringResource(R.string.subagent_library_page_title)) }
                }
                if (repairs.isEmpty()) libraryButton()
                repairs.forEachIndexed { index, repair ->
                    RepairRow(
                        reason = repair.reason,
                        editable = editable,
                        additionalAction = if (index == repairs.lastIndex) libraryButton else null,
                        onRepair = repair.onRepair,
                    )
                }
                if (mode != CollaborationMode.SOLO) {
                    val fixed = config.stewardModelId
                    val model = fixed?.let(Uuid::parseOrNull)?.let { settings.findModelById(it) }
                    SubagentModelRow(stringResource(R.string.collab_model), fixed, editable, false, config.stewardCliEffort) { id, effort ->
                        save(config.copy(stewardModelId = id, stewardCliEffort = effort))
                    }
                    val invalid = fixed != null && (model == null || model.type != ModelType.CHAT ||
                        !model.findProvider(settings.providers, false).acceptsSavedSelection ||
                        !model.findProvider(settings.providers).acceptsSavedSelection)
                    val modelProblem = reasons["companion"] ?: reasons["agy"] ?: (backend as? CompanionEngine.StewardBackend.Unavailable)?.reason
                    if (invalid || !missingFusion && modelProblem != null && presets != null) {
                        RepairRow(modelProblem ?: stringResource(R.string.collab_status_role_model), editable) {
                            if (mode == CollaborationMode.FUSION && reasons["companion"] != null && preview?.codes?.get("companion") == "parameters") openEditor(Editor.SPECIALIST)
                            else repairModel()
                        }
                    }
                    FormSwitch(stringResource(R.string.collab_auto), config.autoFollow, editable) {
                        save(config.copy(autoFollow = it))
                    }
                }
                if (mode != CollaborationMode.SOLO) {
                    ActionRow(stringResource(R.string.collab_instructions), config.instructions, editable) {
                        openEditor(Editor.INSTRUCTIONS)
                    }
                }
                if (explicit != null) {
                    TextButton(onClick = { save(null) }, enabled = editable) {
                        Text(stringResource(if (route == null) R.string.collab_restore_auto else R.string.collab_follow_assistant))
                    }
                } else if (route == null) {
                    Hint(stringResource(R.string.collab_auto_scope))
                }
                if (route != null && library != null) InboxPanel(route, focusInboxItem, sharedInboxItems)
            }
        }
    }
    editor?.let { page ->
        var displayed by remember(page, assistant.id, conversationId) { mutableStateOf(config) }
        var instructions by remember(page, assistant.id, conversationId) { mutableStateOf(displayed.instructions) }
        var pool by remember(page, assistant.id, conversationId) { mutableStateOf(displayed.enabledSpecialistIds) }
        LaunchedEffect(page, config.instructions, selected) {
            when {
                page == Editor.INSTRUCTIONS && instructions == displayed.instructions -> {
                    instructions = config.instructions
                    displayed = config
                }
                page == Editor.POOL && pool == displayed.enabledSpecialistIds -> {
                    pool = selected
                    displayed = config
                }
            }
        }
        val conflict = when (page) {
            Editor.INSTRUCTIONS -> config.instructions != displayed.instructions && instructions != config.instructions
            Editor.POOL -> config.enabledSpecialistIds != displayed.enabledSpecialistIds && pool != config.enabledSpecialistIds
            Editor.SPECIALIST -> false
        }
        ModalBottomSheet(
            onDismissRequest = { if (!busy) closeEditor() },
            modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
            sheetGesturesEnabled = !busy,
        ) {
            Column(Modifier.imePadding().padding(horizontal = AppSpacing.sm)) {
                Text(stringResource(when (page) {
                    Editor.SPECIALIST -> R.string.collab_assistant
                    Editor.POOL -> R.string.collab_preview_scope
                    Editor.INSTRUCTIONS -> R.string.collab_instructions
                }), style = MaterialTheme.typography.compactSheetTitle)
                if (failed) Hint(stringResource(R.string.collab_save_failed), true)
                if (page != Editor.INSTRUCTIONS && presets == null) Hint(stringResource(R.string.collab_corrupt), true)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    if (conflict) {
                        Hint(stringResource(R.string.collab_edit_conflict), true)
                        val latest = if (page == Editor.INSTRUCTIONS) config.instructions else selected?.joinToString(" · ") { id ->
                            poolOptions.find { it.id == id }?.let { "${it.name} · ${it.key}" } ?: id
                        } ?: stringResource(R.string.collab_library_default)
                        Text(stringResource(R.string.collab_current_value) + "\n" + latest.ifBlank { "—" })
                        TextButton(onClick = {
                            if (page == Editor.INSTRUCTIONS) instructions = config.instructions else pool = selected
                            displayed = config
                            failed = false
                        }) { Text(stringResource(R.string.collab_use_latest)) }
                    }
                    if (page == Editor.INSTRUCTIONS) {
                        OutlinedTextField(
                            instructions,
                            onValueChange = { instructions = it },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 4,
                            maxLines = 10,
                        )
                    } else {
                        if (page == Editor.POOL) {
                            if (mode != CollaborationMode.SOLO) {
                                FormSwitch(stringResource(R.string.work_delegate, stringResource(
                                    if (mode == CollaborationMode.TRINE) R.string.board_steward_title else R.string.collab_assistant,
                                )), config.companionSubagents, editable) {
                                    submit { onSave(config.copy(companionSubagents = it), config, false) }
                                }
                            }
                            FormSwitch(stringResource(R.string.work_redispatch), config.allowRedispatch, editable) {
                                submit { onSave(config.copy(allowRedispatch = it), config, false) }
                            }
                            FormSwitch(stringResource(R.string.collab_library_default), pool == null, editable) {
                                pool = if (it) null else poolOptions.filter { p -> p.enabled }.map { p -> p.id }.toSet()
                            }
                            TextButton(onClick = { pool = emptySet() }, enabled = editable) {
                                Text(stringResource(R.string.collab_none))
                            }
                        }
                        val single = page == Editor.SPECIALIST
                        val directory = if (!single && route != null && !inactiveSolo && presets != null &&
                            (legacy || selected != null)
                        ) currentPreview(route, includeUnselected = true, refresh = refresh) else previewResult
                        val issues = directory?.getOrNull()?.unavailable.orEmpty()
                        val modelIssues = if (single && route != null) {
                            val engine: CompanionEngine = koinInject()
                            remember(route.identity, route.board, route.presets, settings) {
                                poolOptions.filter { it.enabled }.mapNotNull { role ->
                                    val candidate = route.conversation.copy(collaborationOverride = config.copy(fusionSpecialistId = role.id, overrideFields = null))
                                    val target = engine.resolveBackend(candidate, route.board, settings, route.presets)
                                    (target as? CompanionEngine.StewardBackend.Unavailable)?.let { role.id to it.reason }
                                }.toMap()
                            }
                        } else emptyMap()
                        val commonModelIssue = modelIssues.values.distinct().singleOrNull()
                            ?.takeIf { modelIssues.size == poolOptions.count { role -> role.enabled } }
                        if (single && specialist?.builtinKind != null) {
                            Text(specialist.name, style = MaterialTheme.typography.formLabel)
                            Hint(stringResource(R.string.collab_preview_board_only), warning = true)
                        }
                        when {
                            single -> commonModelIssue?.let { Hint(it, warning = true) }
                            inactiveSolo -> Hint(stringResource(R.string.dispatch_paused))
                            directory?.isFailure == true -> Hint(stringResource(R.string.collab_preview_failed))
                            else -> (issues["*"] ?: issues["companion"] ?: issues["agy"] ?: issues["workspace"]
                                ?: issues["main"]?.takeIf { mode == CollaborationMode.SOLO })?.let { Hint(it, warning = true) }
                        }
                        poolOptions.forEach { entry ->
                            val checked = if (single) entry.id == specialistId else pool?.contains(entry.id) ?: entry.enabled
                            val enabled = editable && (entry.enabled || !single && checked)
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 54.dp).clickable(enabled = enabled) {
                                    if (single) save(config.copy(fusionSpecialistId = entry.id))
                                    else {
                                        val base = pool ?: poolOptions.filter { it.enabled }.map { it.id }.toSet()
                                        pool = if (checked) base - entry.id else base + entry.id
                                    }
                                },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (single) RadioButton(checked, null, enabled = enabled) else Checkbox(checked, null, enabled = enabled)
                                Column(Modifier.padding(AppSpacing.xs)) {
                                    Text(if (poolOptions.count { it.name == entry.name } > 1) "${entry.name} · ${entry.key}" else entry.name, style = MaterialTheme.typography.formLabel)
                                    val issue = when {
                                        !entry.enabled -> stringResource(R.string.collab_status_role_disabled)
                                        single -> modelIssues[entry.id]?.takeUnless { it == commonModelIssue }
                                        else -> issues[entry.key]
                                    }
                                    if (issue != null) Hint(issue, warning = checked)
                                    else Hint(entry.description)
                                    directory?.getOrNull()?.roleTools?.get(entry.id)?.let { available ->
                                        Hint(available.joinToString(" · ").ifBlank { stringResource(R.string.collab_preview_no_tools) })
                                    }
                                }
                            }
                        }
                        if (page == Editor.POOL) {
                            pool.orEmpty().filter { id -> poolOptions.none { it.id == id } }.forEach { id ->
                                FormSwitch(stringResource(R.string.collab_missing, id), true, editable) { pool = pool.orEmpty() - id }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(enabled = !busy, onClick = ::closeEditor) { Text(stringResource(R.string.cancel)) }
                    if (page != Editor.SPECIALIST) {
                        Button(enabled = editable && (page == Editor.INSTRUCTIONS || presets != null), onClick = {
                            val base = if (conflict) config else displayed
                            save(if (page == Editor.INSTRUCTIONS) base.copy(instructions = instructions)
                                else base.copy(enabledSpecialistIds = pool), chooseMode = legacy && page == Editor.POOL,
                                displayed = base)
                        }) { Text(stringResource(when {
                            conflict -> R.string.collab_use_draft
                            legacy && page == Editor.POOL -> R.string.collab_preview_activate
                            else -> R.string.collab_save
                        })) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SubagentModelRow(label: String, id: String?, editable: Boolean, requireTools: Boolean, effort: String?, select: (String?, String?) -> Unit) {
    val providers = LocalSettings.current.providers
    val picker = rememberModelListState(id?.let(Uuid::parseOrNull), providers, ModelType.CHAT) { model, provider ->
        provider.enabled && (!requireTools || isToolCapableChatModel(model)) && model.findProvider(providers)?.enabled == true
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f)) {
            ActionRow(label, picker.currentModel?.selectionLabel(providers, effort) ?: stringResource(
                if (id == null) R.string.collab_follow_model else R.string.collab_status_role_model
            ), editable, picker::open)
        }
        if (id != null) {
            TextButton(enabled = editable, onClick = { select(null, null) }) { Text(stringResource(R.string.dispatch_restore)) }
        }
    }
    ModelListSheet(state = picker, currentCliEffort = effort, onSelectWithEffort = { model, level -> select(model.id.toString(), level) })
}

@Composable
private fun PreviewSummary(route: CompanionRoute, preview: CompanionPreview, hasProblems: Boolean) {
    val fusion = route.mode == CollaborationMode.FUSION
    val entries = if (fusion) preview.tools else preview.names
    if (entries.isEmpty() && !hasProblems) {
        if (fusion) Hint(stringResource(R.string.collab_preview_no_tools))
        else if (route.config.enabledSpecialistIds?.isEmpty() == true) Hint(stringResource(R.string.collab_preview_empty))
        else Hint(stringResource(R.string.collab_preview_count, 0))
        return
    }
    var expanded by remember(route.key, route.mode) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button) { expanded = !expanded },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(if (fusion) R.string.collab_preview_tools else R.string.collab_preview_count, entries.size),
            Modifier.weight(1f),
            style = MaterialTheme.typography.formLabel,
        )
        Text(
            stringResource(if (expanded) R.string.prompt_layout_collapse else R.string.prompt_layout_expand),
            color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelLarge,
        )
    }
    if (expanded && entries.isNotEmpty()) Hint(entries.joinToString(" · "))
}

private val previewGlobalKeys = setOf("main", "companion", "agy", "workspace", "board", "*")

@Composable
private fun ModeChoices(selected: CollaborationMode?, enabled: Boolean, onSelect: (CollaborationMode) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().selectableGroup().height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CollaborationMode.entries.forEach { mode ->
            ChoiceButton(
                selected = mode == selected,
                onClick = { onSelect(mode) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
                role = Role.RadioButton,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                height = 40.dp,
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
                enabled = enabled,
            ) {
                ConnectedChoiceLabel(mode.label, selected = mode == selected, icon = HugeIcons.Tick02)
            }
        }
    }
}

@Composable
private fun ActionRow(label: String, value: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).alpha(if (enabled) 1f else .46f)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.formLabel)
        if (value.isNotBlank()) Text(
            value, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp),
            textAlign = TextAlign.End,
        )
        GlyphIcon(Glyphs.Forward, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun Hint(text: String, warning: Boolean = false, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier,
        style = MaterialTheme.typography.bodySmall,
        color = if (warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun CompanionRoute.InboxItem.materialStatus(): String? = when {
    held -> stringResource(R.string.collab_inbox_held)
    blockedBy != null -> stringResource(R.string.collab_inbox_blocked)
    blocking && budget != null -> stringResource(R.string.collab_inbox_budget, budget.required, budget.available)
    else -> null
}

@Composable
internal fun CompanionOriginal(text: String, modifier: Modifier = Modifier) {
    val state = rememberLazyListState()
    val width = 2048
    val last = (text.length - 1).coerceAtLeast(0) / width
    fun boundary(offset: Int) = if (text.getOrNull(offset)?.isLowSurrogate() == true) offset - 1 else offset
    Column(modifier) {
        LazyColumn(state = state, modifier = Modifier.heightIn(max = 360.dp)) {
            items(last + 1) { page ->
                val start = page * width
                val end = start + minOf(width, text.length - start)
                SelectionContainer {
                    Text(text.substring(boundary(start), boundary(end)), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (last > 0) Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${state.firstVisibleItemIndex + 1} / ${last + 1}", style = MaterialTheme.typography.labelSmall)
            TextButton(onClick = { state.requestScrollToItem(last + 1) }) {
                Text(stringResource(R.string.chat_page_scroll_to_bottom))
            }
        }
    }
}

@Composable
private fun InboxPanel(
    route: CompanionRoute,
    focusInboxItem: String?,
    sharedInboxItems: List<CompanionRoute.InboxItem>? = null,
) {
    val engine: CompanionEngine = koinInject()
    val items = sharedInboxItems ?: remember(route) { engine.observeInbox(route) }
        .collectAsStateWithLifecycle(emptyList()).value
    val problems by engine.problems.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var busy by remember(route.key) { mutableStateOf(false) }
    var focus by remember(route.key, focusInboxItem) { mutableStateOf(focusInboxItem) }
    var failure by remember(route.key, items) { mutableStateOf<Int?>(null) }
    var removing by remember(route.identity) { mutableStateOf<CompanionRoute.InboxItem?>(null) }
    if (items.isEmpty()) return

    fun submit(entry: CompanionRoute.InboxItem, action: InboxAction) {
        if (busy) return
        busy = true
        failure = null
        scope.launch {
            try {
                when (val result = engine.updateInbox(route.conversation.id, entry.row.id, action, route.identity, entry.revision)) {
                    InboxResult.Done -> if (action == InboxAction.RETRY) {
                        toaster.show(context.getString(R.string.collab_inbox_queued), type = ToastType.Success)
                    }
                    InboxResult.Unavailable -> failure = R.string.collab_retry_failed
                    InboxResult.ImagesUnsupported -> failure = R.string.collab_status_image_unsupported
                    is InboxResult.Blocked -> {
                        focus = result.by
                        failure = R.string.collab_inbox_blocked
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failure = R.string.collab_retry_failed
            } finally {
                busy = false
            }
        }
    }

    removing?.let { entry ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.delete)) },
            text = { Text(stringResource(if (entry.blocking) R.string.collab_remove_continue else R.string.collab_remove_confirm)) },
            dismissButton = {
                TextButton(onClick = { removing = null }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    submit(entry, InboxAction.DISMISS)
                }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
            },
        )
    }
    Text(stringResource(R.string.collab_inbox), style = MaterialTheme.typography.titleSmall)
    problems[route.key]?.let { Hint(it, true) }
    failure?.let { Hint(stringResource(it), true) }
    items.forEach { entry -> key(entry.row.id) {
        val item = entry.row
        val requester = remember { BringIntoViewRequester() }
        LaunchedEffect(focus) {
            if (focus == item.id) {
                requester.bringIntoView()
                focus = null
            }
        }
        val reason = when {
            !entry.accepted && item.target == null -> stringResource(R.string.collab_old_request)
            !entry.accepted -> stringResource(R.string.collab_destination_changed)
            item.source == CompanionEngine.Source.MAIN_TOOL.name && !route.config.mainAware -> stringResource(R.string.collab_hidden)
            item.source == CompanionEngine.Source.BUTTON.name && route.board?.locked == true -> stringResource(R.string.collab_board_locked)
            else -> null
        }
        Surface(
            modifier = Modifier.bringIntoViewRequester(requester),
            color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium,
        ) {
            Column(Modifier.fillMaxWidth().padding(AppSpacing.xs)) {
                if (reason != null) Hint(stringResource(R.string.collab_paused, reason), true)
                entry.materialStatus()?.let { Hint(it, entry.blocking) }
                if (item.images != null) Hint(stringResource(R.string.collab_contains_images))
                var original by remember(entry.revision) { mutableStateOf<String?>(null) }
                val hasText = item.text.isNotEmpty() || entry.needsOriginal
                fun readOriginal(consume: (String) -> Unit) {
                    val loaded = original
                    if (loaded != null) return consume(loaded)
                    if (busy) return
                    busy = true
                    failure = null
                    scope.launch {
                        try {
                            val text = engine.inboxOriginal(route.conversation.id, item.id)
                            if (text == null) failure = R.string.work_error else consume(text)
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            failure = R.string.work_error
                        } finally {
                            busy = false
                        }
                    }
                }
                val expanded = original
                if (expanded != null) CompanionOriginal(expanded)
                else if (hasText) SelectionContainer {
                    Text(
                        item.text, style = MaterialTheme.typography.bodySmall,
                        maxLines = 3, overflow = TextOverflow.Ellipsis,
                    )
                }
                FlowRow {
                    if (entry.blocking) TextButton(enabled = !busy, onClick = { submit(entry, InboxAction.HOLD) }) {
                        Text(stringResource(R.string.collab_inbox_hold))
                    }
                    if (entry.blockedBy != null) TextButton(onClick = { focus = entry.blockedBy }) {
                        Text(stringResource(R.string.collab_inbox_locate))
                    } else TextButton(enabled = !busy && entry.canRetry, onClick = { submit(entry, InboxAction.RETRY) }) {
                        Text(stringResource(R.string.collab_retry_here))
                    }
                    if (hasText) {
                        TextButton(enabled = !busy, onClick = {
                            if (original != null) original = null else readOriginal { original = it }
                        }) {
                            Text(stringResource(if (original != null) R.string.collab_inbox_collapse else R.string.collab_inbox_expand))
                        }
                        TextButton(enabled = !busy, onClick = {
                            readOriginal {
                                if (context.writeClipboardText(it)) {
                                    toaster.show(context.getString(R.string.copied), type = ToastType.Success)
                                }
                            }
                        }) { Text(stringResource(R.string.copy)) }
                    }
                    TextButton(enabled = !busy, onClick = { removing = entry }) { Text(stringResource(R.string.delete)) }
                }
            }
        }
    } }
}

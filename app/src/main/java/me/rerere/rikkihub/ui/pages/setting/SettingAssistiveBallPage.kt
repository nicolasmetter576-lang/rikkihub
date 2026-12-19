package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.components.ai.selectionLabel
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.text.style.TextAlign
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import me.rerere.rikkihub.ui.components.ui.FilterChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Scaffold
import me.rerere.rikkihub.ui.components.ui.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ModelType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.creator.visibleAssistants
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.assistive.AssistiveActionRef
import me.rerere.rikkihub.data.assistive.AssistiveAutoHidePage
import me.rerere.rikkihub.data.assistive.AssistiveBallExportBundle
import me.rerere.rikkihub.data.assistive.AssistiveBallImport
import me.rerere.rikkihub.data.assistive.AssistiveBuiltInAction
import me.rerere.rikkihub.data.assistive.AssistiveMenuEntry
import me.rerere.rikkihub.data.assistive.AssistiveNotePasteMode
import me.rerere.rikkihub.data.assistive.AssistiveProfile
import me.rerere.rikkihub.data.assistive.AssistivePlaceholder
import me.rerere.rikkihub.data.assistive.AssistivePostAction
import me.rerere.rikkihub.data.assistive.AssistiveQuickInstruction
import me.rerere.rikkihub.data.assistive.MAX_ASSISTIVE_TEMPLATE_LENGTH
import me.rerere.rikkihub.data.assistive.assistiveAssistant
import me.rerere.rikkihub.data.assistive.assistiveChatModel
import me.rerere.rikkihub.data.assistive.minimumAssistiveSlots
import me.rerere.rikkihub.data.datastore.Settings as AppSettings
import me.rerere.rikkihub.data.privilege.PrivilegeLocalStore
import me.rerere.rikkihub.data.privilege.PrivilegeService
import me.rerere.rikkihub.service.AssistiveForegroundState
import me.rerere.rikkihub.service.AssistiveKeepAliveCoordinator
import me.rerere.rikkihub.service.AssistiveKeepAliveService
import me.rerere.rikkihub.service.accessibility.RikkihubAccessibilityService
import me.rerere.rikkihub.ui.components.ai.ModelListSheet
import me.rerere.rikkihub.ui.components.ai.rememberModelListState
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.floating.assistive.AssistiveGridMenu
import me.rerere.rikkihub.ui.floating.assistive.StopAssistiveDialog
import me.rerere.rikkihub.ui.floating.assistive.requestAssistiveOverlayPermission
import me.rerere.rikkihub.ui.floating.assistive.icon
import me.rerere.rikkihub.ui.floating.assistive.label
import me.rerere.rikkihub.ui.floating.assistive.title
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

private enum class GesturePick { LONG_PRESS, DOUBLE_TAP }

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun SettingAssistiveBallPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val config = settings.assistiveBall
    val nav = LocalNavController.current
    val coordinator: AssistiveKeepAliveCoordinator = koinInject()
    val localStore: PrivilegeLocalStore = koinInject()
    val privilege: PrivilegeService = koinInject()
    val local by localStore.state.collectAsStateWithLifecycle()
    val rootStatus by privilege.status.collectAsStateWithLifecycle()
    val accessibility by RikkihubAccessibilityService.status.collectAsStateWithLifecycle()
    val foreground by AssistiveKeepAliveService.state.collectAsStateWithLifecycle()
    val instructions = config.quickInstructions
    var instructionEdit by remember { mutableStateOf<AssistiveQuickInstruction?>(null) }
    var generatingQuickSend by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val clip = LocalClipboardManager.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var previewOpacity by remember(config.opacity) { mutableStateOf(config.opacity) }
    var hasPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var batteryExempt by remember { mutableStateOf(coordinator.batteryExempt()) }
    var inApp by rememberSaveable { mutableStateOf(true) }
    var pickingGesture by remember { mutableStateOf<GesturePick?>(null) }
    var importEpoch by remember { mutableStateOf(0) }
    var imported by remember { mutableStateOf<AssistiveBallImport?>(null) }
    var confirmStopAssistive by rememberSaveable { mutableStateOf(false) }
    var colorOsGuide by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(rootStatus.overlayAllowed, rootStatus.batteryExempt) {
        hasPermission = Settings.canDrawOverlays(context)
        batteryExempt = coordinator.batteryExempt()
    }

    LifecycleResumeEffect(Unit) {
        hasPermission = Settings.canDrawOverlays(context)
        batteryExempt = coordinator.batteryExempt()
        onPauseOrDispose {}
    }

    fun appInfo() {
        val uri = "package:${context.packageName}".toUri()
        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
    }

    fun requestBatteryExemption() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri())
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: SecurityException) {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    fun changeProfile(transform: (AssistiveProfile) -> AssistiveProfile) {
        val appProfile = inApp
        vm.updateAssistiveBall { latest ->
            val updated = transform(latest.profileFor(appProfile)).copy(customizedByUser = true)
            if (appProfile) latest.copy(inAppProfile = updated)
            else latest.copy(externalProfile = updated)
        }
    }

    fun fileError() = toaster.show(context.getString(R.string.assistive_import_failed))

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                imported = withContext(Dispatchers.IO) {
                    val bytes = checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                        val buffer = ByteArray(AssistiveBallExportBundle.MAX_BYTES + 1)
                        var size = 0
                        while (size < buffer.size) {
                            val read = input.read(buffer, size, buffer.size - size)
                            if (read <= 0) break
                            size += read
                        }
                        buffer.copyOf(size)
                    }
                    AssistiveBallExportBundle.decode(bytes)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fileError()
            }
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            try {
                val latest = vm.settings.value.assistiveBall
                withContext(Dispatchers.IO) {
                    val bytes = AssistiveBallExportBundle.encode(latest)
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                }
                toaster.show(context.getString(R.string.assistive_export_done))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toaster.show(context.getString(R.string.assistive_export_failed))
            }
        }
    }

    val profile = config.profileFor(inApp)
    Scaffold(
        topBar = {
            AppTopBar(
                title = { Text(stringResource(R.string.setting_page_assistive_ball)) },
                navigationIcon = { BackButton() },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { padding ->
        LazyColumn(
            state = rememberSettingSearchListState(Screen.SettingAssistiveBall),
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                CardGroup {
                    switchItem(
                        checked = config.enabled && !local.userStoppedAssistiveBall,
                        onCheckedChange = { enabled ->
                            coordinator.setBallEnabled(enabled)
                            if (enabled && !hasPermission && !(local.rootEnabled && local.rootKeepAliveEnabled)) context.requestAssistiveOverlayPermission()
                        },
                        searchKey = R.string.assistive_enabled,
                    ) { Text(stringResource(R.string.assistive_enabled)) }
                    if (accessibility.keepAliveConnected) {
                        item(
                            onClick = { confirmStopAssistive = true },
                            searchKey = R.string.assistive_stop_all,
                        ) { Text(stringResource(R.string.assistive_stop_all)) }
                    }
                    switchItem(config.autoHide, { value -> vm.updateAssistiveBall { it.copy(autoHide = value) } },
                        searchKey = R.string.assistive_auto_hide) { Text(stringResource(R.string.assistive_auto_hide)) }
                    switchItem(config.stripWhileGenerating, { value -> vm.updateAssistiveBall { it.copy(stripWhileGenerating = value) } },
                        searchKey = R.string.assistive_strip) { Text(stringResource(R.string.assistive_strip)) }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.assistive_opacity)) },
                        searchKey = R.string.assistive_opacity,
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Slider(value = previewOpacity, onValueChange = { previewOpacity = it }, valueRange = 0.3f..1f,
                                onValueChangeFinished = {
                                    val opacity = previewOpacity
                                    vm.updateAssistiveBall { it.copy(opacity = opacity) }
                                },
                                modifier = Modifier.weight(1f).padding(end = 8.dp))
                            Text(
                                "${(previewOpacity * 100).roundToInt()}%",
                                modifier = Modifier.widthIn(min = 48.dp),
                                textAlign = TextAlign.End,
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }
            }
            item {
                CardGroup {
                    formItem(
                        headlineContent = {
                            ConnectedChoiceButtons(
                                options = listOf(true, false),
                                selected = inApp,
                                onSelect = { inApp = it },
                                minHeight = 38.dp,
                            ) { localProfile, selected ->
                                val title = if (localProfile) R.string.assistive_in_app else R.string.assistive_external
                                ConnectedChoiceLabel(stringResource(title), selected)
                            }
                        },
                        searchKey = R.string.assistive_grid,
                    ) {
                        androidx.compose.runtime.key(inApp, importEpoch) {
                            AssistiveMenuPreview(
                                slots = profile.slots,
                                instructions = instructions,
                                inApp = inApp,
                                opacity = previewOpacity,
                                changeSlots = { transform ->
                                    changeProfile { previous -> previous.copy(slots = transform(previous.slots)) }
                                },
                            )
                        }
                    }
                    item(
                        onClick = { pickingGesture = GesturePick.LONG_PRESS },
                        trailingContent = {
                            Text(
                                profile.gestures.longPress?.title(instructions) ?: stringResource(R.string.assistive_unbound),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        },
                        searchKey = R.string.assistive_long_press,
                    ) { Text(stringResource(R.string.assistive_long_press)) }
                    item(
                        onClick = { pickingGesture = GesturePick.DOUBLE_TAP },
                        trailingContent = {
                            Text(
                                profile.gestures.doubleTap?.title(instructions) ?: stringResource(R.string.assistive_unbound),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        },
                        searchKey = R.string.assistive_double_tap,
                    ) { Text(stringResource(R.string.assistive_double_tap)) }
                }
            }
            item {
                CardGroup {
                    formItem(
                        headlineContent = { Text(stringResource(R.string.assistive_instructions)) },
                        searchKey = R.string.assistive_instructions,
                    ) {
                        for ((index, instruction) in instructions.withIndex()) {
                            androidx.compose.runtime.key(instruction.id) {
                                EditableAssistiveRow(
                                    title = instruction.name,
                                    index = index,
                                    count = instructions.size,
                                    onEdit = { instructionEdit = instruction },
                                    onMove = { target ->
                                        val offset = target - index
                                        vm.updateAssistiveBall { previous ->
                                            val items = previous.quickInstructions.toMutableList()
                                            val current = items.indexOfFirst { it.id == instruction.id }
                                            val destination = current + offset
                                            if (current >= 0 && destination in items.indices) items.add(destination, items.removeAt(current))
                                            previous.copy(quickInstructions = items)
                                        }
                                    },
                                    onRemove = {
                                        vm.updateAssistiveBall { previous ->
                                            previous.copy(quickInstructions = previous.quickInstructions.filterNot { it.id == instruction.id })
                                        }
                                    },
                                )
                                if ((instruction.assistantId != null && settings.assistiveAssistant(instruction.assistantId) == null) ||
                                    (instruction.modelId != null && Uuid.parseOrNull(instruction.modelId)?.let(settings::assistiveChatModel) == null)
                                ) {
                                    Text(stringResource(R.string.assistive_instruction_rebind),
                                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                            TextButton(onClick = {
                                instructionEdit = AssistiveQuickInstruction(Uuid.random().toString(), "", "")
                            }) { Text(stringResource(R.string.assistive_instruction_add)) }
                            TextButton(onClick = { generatingQuickSend = true }) {
                                Text(stringResource(R.string.assistive_instruction_quick_send))
                            }
                        }
                    }
                }
            }
            item {
                CardGroup {
                    formItem(
                        headlineContent = { Text(stringResource(R.string.note_paste_mode)) },
                        searchKey = R.string.note_paste_mode,
                    ) {
                        ConnectedChoiceButtons(
                            options = AssistiveNotePasteMode.entries,
                            selected = config.notePasteMode,
                            onSelect = { mode -> vm.updateAssistiveBall { it.copy(notePasteMode = mode) } },
                            minHeight = 38.dp,
                        ) { mode, selected ->
                            val label = when (mode) {
                                AssistiveNotePasteMode.ASK_EVERY_TIME -> R.string.note_paste_ask
                                AssistiveNotePasteMode.AS_TEXT -> R.string.note_paste_text
                                AssistiveNotePasteMode.AS_FILE -> R.string.note_paste_file
                            }
                            ConnectedChoiceLabel(stringResource(label), selected)
                        }
                        Text(
                            stringResource(R.string.note_paste_threshold, settings.displaySetting.pasteLongTextThreshold),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            item {
                CardGroup {
                    switchItem(config.panelLocked, { value -> vm.updateAssistiveBall { it.copy(panelLocked = value) } },
                        supportingContent = { Text(stringResource(R.string.assistive_panel_locked_desc)) },
                        searchKey = R.string.assistive_panel_locked) { Text(stringResource(R.string.assistive_panel_locked)) }
                    switchItem(config.panelOutsideScrim, { value -> vm.updateAssistiveBall { it.copy(panelOutsideScrim = value) } },
                        enabled = !config.panelLocked,
                        supportingContent = { Text(stringResource(R.string.assistive_panel_scrim_desc)) },
                        searchKey = R.string.assistive_panel_scrim) { Text(stringResource(R.string.assistive_panel_scrim)) }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.assistive_hide_pages)) },
                        searchKey = R.string.assistive_hide_pages,
                    ) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AssistiveAutoHidePage.entries.forEach { page ->
                                val title = when (page) {
                                    AssistiveAutoHidePage.EDITOR -> R.string.assistive_hide_editor
                                    AssistiveAutoHidePage.READER -> R.string.assistive_hide_reader
                                    AssistiveAutoHidePage.TERMINAL -> R.string.assistive_hide_terminal
                                }
                                FilterChip(page in config.autoHidePages, onClick = {
                                    vm.updateAssistiveBall { previous ->
                                        val pages = previous.autoHidePages
                                        previous.copy(autoHidePages = if (page in pages) pages - page else pages + page)
                                    }
                                }, label = { Text(stringResource(title)) })
                            }
                        }
                    }
                }
            }
            item {
                CardGroup {
                    item(
                        onClick = { context.requestAssistiveOverlayPermission() },
                        supportingContent = { Text(stringResource(
                            if (hasPermission) R.string.assistive_overlays_granted else R.string.assistive_overlays_app_only,
                        )) },
                        searchKey = R.string.assistive_overlay_permission,
                    ) { Text(stringResource(R.string.assistive_overlay_permission)) }
                    switchItem(config.showOnBoot, { value -> vm.updateAssistiveBall { it.copy(showOnBoot = value) } },
                        searchKey = R.string.assistive_show_on_boot) { Text(stringResource(R.string.assistive_show_on_boot)) }
                    switchItem(
                        checked = local.keepAliveForegroundService,
                        onCheckedChange = { coordinator.setForegroundKeepAlive(it) },
                        supportingContent = {
                            Text(stringResource(when (foreground) {
                                AssistiveForegroundState.IDLE -> R.string.privilege_status_inactive
                                AssistiveForegroundState.STARTING -> R.string.assistive_keep_alive_starting
                                AssistiveForegroundState.RUNNING -> R.string.privilege_status_active
                                AssistiveForegroundState.BLOCKED -> R.string.assistive_keep_alive_blocked
                            }))
                        },
                        searchKey = R.string.assistive_keep_alive_title,
                    ) { Text(stringResource(R.string.assistive_keep_alive_title)) }
                    item(
                        onClick = if (batteryExempt) null else ::requestBatteryExemption,
                        supportingContent = { Text(stringResource(privilegeEffectLabel(batteryExempt))) },
                        trailingContent = if (batteryExempt) null else {
                            { Text(stringResource(R.string.assistive_battery_request)) }
                        },
                        searchKey = R.string.assistive_battery_exemption,
                    ) { Text(stringResource(R.string.assistive_battery_exemption)) }
                    item(
                        supportingContent = { Text(stringResource(if (accessibility.keepAliveConnected)
                            R.string.assistive_accessibility_connected else R.string.assistive_accessibility_disconnected)) },
                        searchKey = R.string.assistive_accessibility_keep_alive,
                    ) { Text(stringResource(R.string.assistive_accessibility_keep_alive)) }
                    item(
                        supportingContent = { Text(stringResource(privilegeEffectLabel(accessibility.selectionReadable))) },
                        searchKey = R.string.assistive_selection_readable,
                    ) { Text(stringResource(R.string.assistive_selection_readable)) }
                    switchItem(
                        checked = local.accessibilitySelectionCapture,
                        onCheckedChange = { coordinator.setSelectionCapture(it) },
                        searchKey = R.string.assistive_selection_capture,
                    ) { Text(stringResource(R.string.assistive_selection_capture)) }
                    if (Build.VERSION.SDK_INT >= 33 && !accessibility.keepAliveConnected) {
                        item(
                            onClick = ::appInfo,
                            supportingContent = { Text(stringResource(R.string.assistive_accessibility_restricted_guide)) },
                        ) { Text(stringResource(R.string.assistive_app_info)) }
                    }
                    item(
                        onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                        searchKey = R.string.assistive_accessibility_settings,
                    ) { Text(stringResource(R.string.assistive_accessibility_settings)) }
                    switchItem(
                        checked = local.rootKeepAliveEnabled,
                        onCheckedChange = { coordinator.setRootKeepAlive(it) },
                        enabled = local.rootEnabled || local.rootKeepAliveEnabled,
                        supportingContent = { Text(stringResource(privilegeEffectLabel(rootStatus.watchdogRunning))) },
                        searchKey = R.string.assistive_root_keep_alive,
                    ) { Text(stringResource(R.string.assistive_root_keep_alive)) }
                    item(
                        onClick = { nav.navigate(Screen.SettingRootPrivilege) },
                        searchKey = R.string.setting_page_root_privilege,
                    ) { Text(stringResource(R.string.setting_page_root_privilege)) }
                }
            }
            item {
                CardGroup(title = { Text(stringResource(R.string.assistive_transfer)) }) {
                    item(onClick = { importer.launch(arrayOf("application/json", "text/*", "application/octet-stream")) }, searchKey = R.string.assistive_import_file) {
                        Text(stringResource(R.string.assistive_import_file))
                    }
                    item(onClick = { exporter.launch("rikkihub-floating-window.json") }, searchKey = R.string.assistive_export_file) {
                        Text(stringResource(R.string.assistive_export_file))
                    }
                    item(onClick = {
                        runCatching {
                            val text = checkNotNull(clip.getText()?.text)
                            require(text.length <= AssistiveBallExportBundle.MAX_BYTES)
                            AssistiveBallExportBundle.decode(text.encodeToByteArray())
                        }.onSuccess { imported = it }.onFailure { fileError() }
                    }, searchKey = R.string.assistive_import_clipboard) { Text(stringResource(R.string.assistive_import_clipboard)) }
                    item(onClick = {
                        runCatching {
                            clip.setText(AnnotatedString(AssistiveBallExportBundle.encode(vm.settings.value.assistiveBall).decodeToString()))
                        }.onSuccess { toaster.show(context.getString(R.string.copied)) }
                            .onFailure { toaster.show(context.getString(R.string.assistive_export_failed)) }
                    }, searchKey = R.string.assistive_export_clipboard) { Text(stringResource(R.string.assistive_export_clipboard)) }
                }
            }
            item {
                CardGroup {
                    item(onClick = { colorOsGuide = true }, searchKey = R.string.assistive_coloros) { Text(stringResource(R.string.assistive_coloros)) }
                }
            }
        }
    }

    instructionEdit?.let { instruction ->
        AssistiveInstructionEditor(instruction, settings, onDismiss = { instructionEdit = null }) { updated ->
            vm.updateAssistiveBall { previous ->
                val existing = previous.quickInstructions.indexOfFirst { it.id == instruction.id }
                when {
                    existing >= 0 -> previous.copy(quickInstructions = previous.quickInstructions.map {
                        if (it.id == updated.id) updated else it
                    })
                    instruction.name.isBlank() -> previous.copy(quickInstructions = previous.quickInstructions + updated)
                    else -> previous
                }
            }
            instructionEdit = null
        }
    }
    if (generatingQuickSend) {
        AssistiveQuickSendDialog(settings, onDismiss = { generatingQuickSend = false }) { assistantId, modelId, effort ->
            val currentSettings = vm.settings.value
            val assistant = currentSettings.assistants.firstOrNull { it.id == assistantId && it.enabled }
                ?: return@AssistiveQuickSendDialog
            if (modelId != null && currentSettings.assistiveChatModel(modelId) == null) return@AssistiveQuickSendDialog
            val assistantName = assistant.name.ifBlank { context.getString(R.string.assistant_page_default_assistant) }
            val created = AssistiveQuickInstruction(
                id = Uuid.random().toString(),
                name = context.getString(R.string.assistive_instruction_send_to_name, assistantName),
                template = AssistivePlaceholder.SELECTION.token,
                assistantId = assistant.id.toString(),
                modelId = modelId?.toString(),
                cliEffort = effort,
                postAction = AssistivePostAction.NONE,
            )
            vm.updateAssistiveBall { latest -> latest.copy(quickInstructions = latest.quickInstructions + created) }
            generatingQuickSend = false
        }
    }
    pickingGesture?.let { gesture ->
        AssistiveActionPicker(
            inApp = inApp,
            instructions = instructions,
            allowUnbound = true,
            onDismiss = { pickingGesture = null },
            select = { action ->
                changeProfile { previous ->
                    val bindings = previous.gestures
                    previous.copy(gestures = when (gesture) {
                        GesturePick.LONG_PRESS -> bindings.copy(longPress = action)
                        GesturePick.DOUBLE_TAP -> bindings.copy(doubleTap = action)
                    })
                }
                pickingGesture = null
            },
        )
    }
    imported?.let { bundle ->
        AlertDialog(
            onDismissRequest = { imported = null },
            title = { Text(stringResource(R.string.assistive_import_title)) },
            text = { Text(stringResource(R.string.assistive_import_summary, bundle.skipped, bundle.clipped, bundle.restoredMenus)) },
            confirmButton = {
                TextButton(onClick = {
                    coordinator.setBallEnabled(bundle.config.enabled, imported = bundle.config)
                    importEpoch++
                    imported = null
                }) { Text(stringResource(R.string.assistive_import_apply)) }
            },
            dismissButton = { TextButton(onClick = { imported = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (confirmStopAssistive) {
        StopAssistiveDialog(onDismiss = { confirmStopAssistive = false })
    }
    if (colorOsGuide) {
        AlertDialog(
            onDismissRequest = { colorOsGuide = false },
            title = { Text(stringResource(R.string.assistive_coloros)) },
            text = { Text(stringResource(R.string.assistive_coloros_guide)) },
            confirmButton = {
                TextButton(onClick = { colorOsGuide = false; appInfo() }) {
                    Text(stringResource(R.string.assistive_app_info))
                }
            },
            dismissButton = { TextButton(onClick = { colorOsGuide = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

private data class OpenFolderPreview(
    val index: Int,
    val expectedSlotCount: Int,
    val baseSlots: List<AssistiveMenuEntry>,
    val optimistic: AssistiveMenuEntry.Folder? = null,
)

private sealed interface SlotPickChoice {
    data class PickAction(val action: AssistiveActionRef) : SlotPickChoice
    data object Remove : SlotPickChoice
    data object MakeFolder : SlotPickChoice
}

private data class SlotEditRequest(
    val canRemove: Boolean,
    val folderOptionLabel: Int?,
    val onChoose: (SlotPickChoice) -> Unit,
)

@Composable
private fun AssistiveMenuPreview(
    slots: List<AssistiveMenuEntry>,
    instructions: List<AssistiveQuickInstruction>,
    inApp: Boolean,
    opacity: Float,
    changeSlots: ((List<AssistiveMenuEntry>) -> List<AssistiveMenuEntry>) -> Unit,
) {
    val defaultFolderName = stringResource(R.string.assistive_folder)
    var openFolder by remember { mutableStateOf<OpenFolderPreview?>(null) }
    var slotEdit by remember { mutableStateOf<SlotEditRequest?>(null) }
    var renamingFolder by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(slots, openFolder) {
        val state = openFolder ?: return@LaunchedEffect
        val live = slots.getOrNull(state.index) as? AssistiveMenuEntry.Folder
        val pendingLanded = state.optimistic != null && slots.size == state.expectedSlotCount && live == state.optimistic
        val stillWaiting = state.optimistic != null && !pendingLanded && slots == state.baseSlots
        if (stillWaiting) return@LaunchedEffect
        openFolder = if (slots.size == state.expectedSlotCount && live != null) {
            if (state.optimistic == null && state.baseSlots == slots) state
            else OpenFolderPreview(state.index, slots.size, slots)
        } else {
            null
        }
    }

    val activeFolder: Pair<Int, AssistiveMenuEntry.Folder>? = openFolder?.let { state ->
        val live = slots.getOrNull(state.index) as? AssistiveMenuEntry.Folder
        val pendingLanded = state.optimistic != null && slots.size == state.expectedSlotCount && live == state.optimistic
        val folder = if (state.optimistic != null && !pendingLanded && slots == state.baseSlots) {
            state.optimistic
        } else {
            live?.takeIf { slots.size == state.expectedSlotCount }
        }
        folder?.let { state.index to it }
    }

    fun updateOpenFolder(folderIndex: Int, transform: (AssistiveMenuEntry.Folder) -> AssistiveMenuEntry.Folder) {
        val current = activeFolder?.takeIf { it.first == folderIndex }?.second ?: return
        val updated = transform(current)
        openFolder = OpenFolderPreview(folderIndex, slots.size, slots, optimistic = updated)
        changeSlots { latest ->
            if (latest.getOrNull(folderIndex) is AssistiveMenuEntry.Folder) {
                latest.toMutableList().apply { this[folderIndex] = updated }
            } else latest
        }
    }

    Column(
        Modifier.fillMaxWidth().graphicsLayer { alpha = opacity },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (activeFolder != null) {
            val (folderIndex, folder) = activeFolder
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(HugeIcons.Folder01, contentDescription = null)
                Text(
                    folder.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { renamingFolder = folder.title }) {
                    Text(stringResource(R.string.common_rename))
                }
                TextButton(onClick = {
                    openFolder = null
                    changeSlots { latest ->
                        latest.filterIndexed { i, _ -> i != folderIndex }.ifEmpty { minimumAssistiveSlots }
                    }
                }) {
                    Text(stringResource(R.string.assistive_remove_folder), color = MaterialTheme.colorScheme.error)
                }
            }
            AssistiveGridMenu(
                entries = folder.items.map { AssistiveMenuEntry.Action(it) },
                instructions = instructions,
                inFolder = true,
                scrollable = false,
                onEntry = { childIndex, _ ->
                    val oldItem = folder.items.getOrNull(childIndex) ?: return@AssistiveGridMenu
                    slotEdit = SlotEditRequest(
                        canRemove = folder.items.size > 1,
                        folderOptionLabel = null,
                    ) { choice ->
                        when (choice) {
                            is SlotPickChoice.PickAction -> updateOpenFolder(folderIndex) { latest ->
                                if (latest.items.getOrNull(childIndex) == oldItem) {
                                    latest.copy(items = latest.items.toMutableList().apply { this[childIndex] = choice.action })
                                } else latest
                            }
                            SlotPickChoice.Remove -> updateOpenFolder(folderIndex) { latest ->
                                if (latest.items.size > 1 && latest.items.getOrNull(childIndex) == oldItem) {
                                    latest.copy(items = latest.items.filterIndexed { i, _ -> i != childIndex })
                                } else latest
                            }
                            SlotPickChoice.MakeFolder -> Unit
                        }
                    }
                },
                onCenter = { openFolder = null },
                onAdd = if (folder.items.size < 8) {
                    {
                        slotEdit = SlotEditRequest(canRemove = false, folderOptionLabel = null) { choice ->
                            if (choice is SlotPickChoice.PickAction) {
                                updateOpenFolder(folderIndex) { latest ->
                                    if (latest.items.size < 8) latest.copy(items = latest.items + choice.action) else latest
                                }
                            }
                        }
                    }
                } else null,
            )
        } else {
            AssistiveGridMenu(
                entries = slots,
                instructions = instructions,
                inFolder = false,
                scrollable = false,
                onEntry = { index, entry ->
                    when (entry) {
                        is AssistiveMenuEntry.Folder -> {
                            openFolder = OpenFolderPreview(index, slots.size, slots)
                        }
                        is AssistiveMenuEntry.Action -> {
                            slotEdit = SlotEditRequest(
                                canRemove = slots.size > 1,
                                folderOptionLabel = R.string.assistive_set_folder,
                            ) { choice ->
                                when (choice) {
                                    is SlotPickChoice.PickAction -> changeSlots { latest ->
                                        if (latest.getOrNull(index) == entry) {
                                            latest.toMutableList().apply { this[index] = AssistiveMenuEntry.Action(choice.action) }
                                        } else latest
                                    }
                                    SlotPickChoice.Remove -> changeSlots { latest ->
                                        if (latest.size > 1 && latest.getOrNull(index) == entry) {
                                            latest.filterIndexed { i, _ -> i != index }.ifEmpty { minimumAssistiveSlots }
                                        } else latest
                                    }
                                    SlotPickChoice.MakeFolder -> {
                                        val created = AssistiveMenuEntry.Folder(defaultFolderName, listOf(entry.action))
                                        openFolder = OpenFolderPreview(index, slots.size, slots, optimistic = created)
                                        changeSlots { latest ->
                                            if (latest.getOrNull(index) == entry) {
                                                latest.toMutableList().apply { this[index] = created }
                                            } else latest
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                onCenter = null,
                onAdd = if (slots.size < 8) {
                    {
                        slotEdit = SlotEditRequest(
                            canRemove = false,
                            folderOptionLabel = R.string.assistive_add_folder,
                        ) { choice ->
                            when (choice) {
                                is SlotPickChoice.PickAction -> changeSlots { latest ->
                                    if (latest.size < 8) latest + AssistiveMenuEntry.Action(choice.action) else latest
                                }
                                SlotPickChoice.MakeFolder -> {
                                    val created = AssistiveMenuEntry.Folder(
                                        defaultFolderName,
                                        listOf(AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.CHAT_PANEL)),
                                    )
                                    openFolder = OpenFolderPreview(slots.size, slots.size + 1, slots, optimistic = created)
                                    changeSlots { latest ->
                                        if (latest.size < 8) latest + created else latest
                                    }
                                }
                                SlotPickChoice.Remove -> Unit
                            }
                        }
                    }
                } else null,
            )
        }
    }

    slotEdit?.let { request ->
        AssistiveActionPicker(
            inApp = inApp,
            instructions = instructions,
            allowUnbound = false,
            canRemove = request.canRemove,
            folderOptionLabel = request.folderOptionLabel,
            onRemove = {
                slotEdit = null
                request.onChoose(SlotPickChoice.Remove)
            },
            onFolderOption = {
                slotEdit = null
                request.onChoose(SlotPickChoice.MakeFolder)
            },
            onDismiss = { slotEdit = null },
            select = { action ->
                slotEdit = null
                if (action != null) request.onChoose(SlotPickChoice.PickAction(action))
            },
        )
    }

    val folderForRename = activeFolder
    if (renamingFolder != null && folderForRename != null) {
        var draft by remember(renamingFolder) { mutableStateOf(renamingFolder.orEmpty()) }
        AlertDialog(
            onDismissRequest = { renamingFolder = null },
            title = { Text(stringResource(R.string.common_rename)) },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.assistive_folder_name)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = draft.isNotBlank(),
                    onClick = {
                        val newTitle = draft.trim()
                        renamingFolder = null
                        updateOpenFolder(folderForRename.first) { it.copy(title = newTitle) }
                    },
                ) { Text(stringResource(R.string.assistive_save)) }
            },
            dismissButton = {
                TextButton(onClick = { renamingFolder = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun EditableAssistiveRow(
    title: String, index: Int, count: Int, onEdit: () -> Unit, onMove: (Int) -> Unit, onRemove: (() -> Unit)?,
) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onEdit, modifier = Modifier.weight(1f)) {
            Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
        }
        IconButton(onClick = { onMove(index - 1) }, enabled = index > 0) {
            Icon(HugeIcons.ArrowUp02, stringResource(R.string.assistive_move_up))
        }
        IconButton(onClick = { onMove(index + 1) }, enabled = index + 1 < count) {
            Icon(HugeIcons.ArrowDown01, stringResource(R.string.assistive_move_down))
        }
        IconButton(onClick = { onRemove?.invoke() }, enabled = onRemove != null) {
            Icon(HugeIcons.Cancel01, stringResource(R.string.assistive_remove))
        }
    }
}

@Composable
private fun AssistiveActionPicker(
    inApp: Boolean,
    instructions: List<AssistiveQuickInstruction>,
    allowUnbound: Boolean,
    canRemove: Boolean = false,
    folderOptionLabel: Int? = null,
    onRemove: () -> Unit = {},
    onFolderOption: () -> Unit = {},
    onDismiss: () -> Unit,
    select: (AssistiveActionRef?) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.assistive_pick_action)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                if (allowUnbound) item {
                    TextButton(onClick = { select(null) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.assistive_unbound))
                    }
                }
                if (canRemove) item {
                    TextButton(onClick = onRemove, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            stringResource(R.string.assistive_remove),
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                if (folderOptionLabel != null) item {
                    TextButton(onClick = onFolderOption, modifier = Modifier.fillMaxWidth()) {
                        Icon(HugeIcons.Folder01, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                        Text(stringResource(folderOptionLabel), modifier = Modifier.weight(1f))
                    }
                }
                items(instructions, key = { it.id }) { instruction ->
                    val action = AssistiveActionRef.Instruction(instruction.id)
                    TextButton(onClick = { select(action) }, modifier = Modifier.fillMaxWidth()) {
                        Icon(action.icon, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                        Text(instruction.name, modifier = Modifier.weight(1f))
                    }
                }
                items(AssistiveBuiltInAction.entries.filter { it.available && (inApp || !it.inAppOnly) }) { action ->
                    TextButton(onClick = { select(AssistiveActionRef.BuiltIn(action)) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(action.label), modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AssistiveQuickSendDialog(
    settings: AppSettings,
    onDismiss: () -> Unit,
    onGenerate: (assistantId: Uuid, modelId: Uuid?, effort: String?) -> Unit,
) {
    val enabledAssistants = settings.visibleAssistants().filter { it.enabled }
    val initialAssistant = enabledAssistants.firstOrNull { it.id == settings.assistantId } ?: enabledAssistants.firstOrNull()
    var assistantId by remember { mutableStateOf(initialAssistant?.id) }
    var modelId by remember { mutableStateOf<Uuid?>(null) }
    var effort by remember { mutableStateOf<String?>(null) }
    var pickAssistant by remember { mutableStateOf(false) }
    val selectedAssistant = enabledAssistants.firstOrNull { it.id == (assistantId ?: initialAssistant?.id) }
    val selectedModel = modelId?.let(settings::assistiveChatModel)
    val models = rememberModelListState(modelId, settings.providers, ModelType.CHAT)
    val defaultAssistant = stringResource(R.string.assistant_page_default_assistant)
    val defaultModel = stringResource(R.string.assistive_instruction_default_model)
    val rebind = stringResource(R.string.assistive_instruction_rebind)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.assistive_instruction_send_to_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.xxs),
            ) {
                Text(stringResource(R.string.assistive_instruction_send_to_desc))
                if (enabledAssistants.isEmpty()) {
                    Text(stringResource(R.string.assistive_instruction_no_enabled_assistant))
                } else {
                    Text(stringResource(R.string.setting_page_assistant), style = MaterialTheme.typography.labelLarge)
                    Box {
                        TextButton(onClick = { pickAssistant = true }) {
                            if (selectedAssistant == null) Text(rebind, color = MaterialTheme.colorScheme.error)
                            else Text(selectedAssistant.name.ifBlank { defaultAssistant })
                        }
                        DropdownMenu(expanded = pickAssistant, onDismissRequest = { pickAssistant = false }) {
                            enabledAssistants.forEach { assistant ->
                                DropdownMenuItem(
                                    text = { Text(assistant.name.ifBlank { defaultAssistant }) },
                                    onClick = {
                                        assistantId = assistant.id
                                        pickAssistant = false
                                    },
                                )
                            }
                        }
                    }
                    Text(stringResource(R.string.assistive_instruction_model), style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                        TextButton(onClick = { models.open() }) {
                            when {
                                modelId == null -> Text(defaultModel)
                                selectedModel == null -> Text(rebind, color = MaterialTheme.colorScheme.error)
                                else -> Text(selectedModel.selectionLabel(settings.providers, effort))
                            }
                        }
                        if (modelId != null) {
                            TextButton(onClick = { modelId = null; effort = null }) { Text(defaultModel) }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = selectedAssistant != null && (modelId == null || selectedModel != null),
                onClick = { selectedAssistant?.let { onGenerate(it.id, modelId, effort) } },
            ) { Text(stringResource(R.string.assistive_instruction_generate)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
    ModelListSheet(models, currentCliEffort = effort, onSelectWithEffort = { model, level ->
        modelId = model.id
        effort = level
    })
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AssistiveInstructionEditor(
    instruction: AssistiveQuickInstruction,
    settings: AppSettings,
    onDismiss: () -> Unit,
    onSave: (AssistiveQuickInstruction) -> Unit,
) {
    var name by remember(instruction) { mutableStateOf(instruction.name) }
    var template by remember(instruction) {
        mutableStateOf(TextFieldValue(instruction.template, TextRange(instruction.template.length)))
    }
    var assistantId by remember(instruction) { mutableStateOf(instruction.assistantId) }
    var effort by remember(instruction) { mutableStateOf(instruction.cliEffort) }
    var modelId by remember(instruction) { mutableStateOf(instruction.modelId) }
    var postAction by remember(instruction) { mutableStateOf(instruction.postAction) }
    var pickAssistant by remember { mutableStateOf(false) }
    val selectedAssistant = assistantId?.let { settings.assistiveAssistant(it) }
    val modelUuid = modelId?.let(Uuid::parseOrNull)
    val selectedModel = modelUuid?.let(settings::assistiveChatModel)
    val models = rememberModelListState(modelUuid, settings.providers, ModelType.CHAT)
    val tooLong = template.text.length > MAX_ASSISTIVE_TEMPLATE_LENGTH
    val rebind = stringResource(R.string.assistive_instruction_rebind)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.assistive_instructions)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.assistive_instruction_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                androidx.compose.material3.OutlinedTextField(
                    value = template,
                    onValueChange = { template = it },
                    label = { Text(stringResource(R.string.assistive_instruction_template)) },
                    isError = tooLong,
                    supportingText = if (tooLong) {
                        { Text(stringResource(R.string.assistive_instruction_template_limit, MAX_ASSISTIVE_TEMPLATE_LENGTH)) }
                    } else null,
                    minLines = 3,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AssistivePlaceholder.entries.forEach { placeholder ->
                        val start = template.selection.min
                        val end = template.selection.max
                        FilterChip(
                            selected = false,
                            enabled = template.text.length - (end - start) + placeholder.token.length <= MAX_ASSISTIVE_TEMPLATE_LENGTH,
                            onClick = {
                                val text = template.text.replaceRange(start, end, placeholder.token)
                                template = TextFieldValue(text, TextRange(start + placeholder.token.length))
                            },
                            label = { Text(placeholder.token) },
                        )
                    }
                }
                Text(stringResource(R.string.setting_page_assistant), style = MaterialTheme.typography.labelLarge)
                Box {
                    val defaultAssistant = stringResource(R.string.assistant_page_default_assistant)
                    TextButton(onClick = { pickAssistant = true }) {
                        if (assistantId == null) Text(stringResource(R.string.assistive_instruction_current_assistant))
                        else if (selectedAssistant == null) Text(rebind, color = MaterialTheme.colorScheme.error)
                        else Text(selectedAssistant.name.ifBlank { defaultAssistant })
                    }
                    DropdownMenu(expanded = pickAssistant, onDismissRequest = { pickAssistant = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.assistive_instruction_current_assistant)) },
                            onClick = { assistantId = null; pickAssistant = false },
                        )
                        settings.visibleAssistants().filter { it.enabled }.forEach { assistant ->
                            DropdownMenuItem(
                                text = { Text(assistant.name.ifBlank { defaultAssistant }) },
                                onClick = { assistantId = assistant.id.toString(); pickAssistant = false },
                            )
                        }
                    }
                }
                Text(stringResource(R.string.assistive_instruction_model), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = { models.open() }) {
                        when {
                            modelId == null -> Text(stringResource(R.string.assistive_instruction_default_model))
                            selectedModel == null -> Text(rebind, color = MaterialTheme.colorScheme.error)
                            else -> Text(selectedModel.selectionLabel(settings.providers, effort))
                        }
                    }
                    if (modelId != null) {
                        TextButton(onClick = { modelId = null; effort = null }) {
                            Text(stringResource(R.string.assistive_instruction_default_model))
                        }
                    }
                }
                Text(stringResource(R.string.assistive_instruction_post_action), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AssistivePostAction.entries.forEach { action ->
                        FilterChip(
                            selected = postAction == action,
                            onClick = { postAction = action },
                            label = { Text(stringResource(when (action) {
                                AssistivePostAction.NONE -> R.string.assistive_instruction_post_none
                                AssistivePostAction.COPY_RESULT -> R.string.assistive_instruction_post_copy
                                AssistivePostAction.SAVE_AS_NOTE -> R.string.assistive_instruction_post_note
                            })) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank() && template.text.isNotBlank() && !tooLong,
                onClick = {
                    onSave(instruction.copy(
                        name = name.trim(), template = template.text,
                        assistantId = assistantId, modelId = modelId, cliEffort = effort, postAction = postAction,
                    ))
                },
            ) { Text(stringResource(R.string.assistive_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
    ModelListSheet(models, currentCliEffort = effort, onSelectWithEffort = { model, level ->
        modelId = model.id.toString()
        effort = level
    })
}

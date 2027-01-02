package me.rerere.rikkihub.ui.pages.assistant.detail

import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.RadioButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import me.rerere.common.prompt.PromptRegistry
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.pages.setting.promptTemplateDisplayName
import org.koin.compose.koinInject
import android.Manifest
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.SubagentEdit
import me.rerere.rikkihub.data.model.newChatGenericSubagentEnabled
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.components.ui.permission.PermissionInfo
import me.rerere.rikkihub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkihub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.utils.hasUsageStatsPermission
import me.rerere.rikkihub.utils.openUsageAccessSettings
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf
import me.rerere.rikkihub.ui.theme.AppSpacing

@Composable
fun AssistantLocalToolPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val assistant by vm.assistant.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            AppTopBar(
                title = {
                    Text(stringResource(R.string.assistant_page_tab_local_tools))
                },
                navigationIcon = {
                    BackButton()
                },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { innerPadding ->
        AssistantLocalToolContent(
            innerPadding = innerPadding,
            assistant = assistant,
            onUpdate = { vm.update(it) }
        )
    }
}

@Composable
private fun AssistantLocalToolContent(
    innerPadding: PaddingValues,
    assistant: Assistant,
    onUpdate: (Assistant) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = AppSpacing.sm)
            .padding(innerPadding)
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        LocalToolSwitches(assistant = assistant, onUpdate = onUpdate)
        PromptTemplatePicker(assistant = assistant, onUpdate = onUpdate)
    }
}

/** 这个助手用哪套提示词模板；不选就跟随全局。搜索工具和已保存的默认提示词始终跟随全局。 */
@Composable
private fun PromptTemplatePicker(assistant: Assistant, onUpdate: (Assistant) -> Unit) {
    val settingsStore = koinInject<SettingsStore>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    val data = PromptRegistry.data
    val chosen = assistant.promptTemplateId?.takeIf { id -> id in data.builtins || settings.promptTemplates.any { it.id == id } }
    val ids = PromptRegistry.BUILTIN_IDS + settings.promptTemplates.map { it.id }
    CardGroup {
        item(
            onClick = { open = true },
            headlineContent = { Text(stringResource(R.string.prompt_tpl_assistant_title)) },
            // 当前值放在说明下面：「跟随全局（模板名）」很长，放右侧会把说明挤成一窄条
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.prompt_tpl_assistant_desc))
                    Text(
                        text = if (chosen == null) {
                            stringResource(R.string.prompt_tpl_assistant_follow, promptTemplateDisplayName(settings.promptTemplateId, settings))
                        } else {
                            promptTemplateDisplayName(chosen, settings)
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            },
        )
    }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(stringResource(R.string.prompt_tpl_assistant_title)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    (listOf<String?>(null) + ids).forEach { id ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onUpdate(assistant.copy(promptTemplateId = id))
                                    open = false
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = chosen == id, onClick = null)
                            Text(
                                text = if (id == null) {
                                    stringResource(R.string.prompt_tpl_assistant_follow, promptTemplateDisplayName(settings.promptTemplateId, settings))
                                } else {
                                    promptTemplateDisplayName(id, settings)
                                },
                                modifier = Modifier.padding(start = 12.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

/** 本地工具开关列表（含屏幕时间、日历的权限处理）。 */
@Composable
private fun LocalToolSwitches(
    assistant: Assistant,
    onUpdate: (Assistant) -> Unit,
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val chat = koinInject<ChatService>()
    val scope = koinInject<AppScope>()
    var savingGeneric by remember(assistant.id) { mutableStateOf(false) }
    val permissionRequiredText =
        stringResource(R.string.assistant_page_local_tools_screen_time_permission_required)

    val calendarPermissionState = rememberPermissionState(
        permissions = setOf(
            PermissionInfo(
                permission = Manifest.permission.READ_CALENDAR,
                displayName = { Text(stringResource(R.string.permission_calendar_read)) },
                usage = { Text(stringResource(R.string.permission_calendar_read_desc)) },
                required = true
            ),
            PermissionInfo(
                permission = Manifest.permission.WRITE_CALENDAR,
                displayName = { Text(stringResource(R.string.permission_calendar_write)) },
                usage = { Text(stringResource(R.string.permission_calendar_write_desc)) },
                required = true
            ),
        )
    )
    PermissionManager(permissionState = calendarPermissionState)

    fun toggleLocalTool(option: LocalToolOption, enabled: Boolean) {
        if (enabled && option == LocalToolOption.ScreenTime && !context.hasUsageStatsPermission()) {
            toaster.show(message = permissionRequiredText, type = ToastType.Warning)
            context.openUsageAccessSettings()
        }
        if (enabled && option == LocalToolOption.Calendar && !calendarPermissionState.allPermissionsGranted) {
            calendarPermissionState.requestPermissions()
            return
        }
        val newLocalTools = if (enabled) {
            assistant.localTools + option
        } else {
            assistant.localTools - option
        }
        onUpdate(assistant.copy(localTools = newLocalTools))
    }

    CardGroup {
        switchItem(
            checked = assistant.newChatGenericSubagentEnabled(),
            enabled = !savingGeneric,
            supportingContent = { Text(stringResource(R.string.dispatch_generic_new_chats)) },
            onCheckedChange = { value ->
                savingGeneric = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            val current = chat.subagentState(assistant.id, null)
                            if (current.generic != value) {
                                chat.editSubagents(assistant.id, null, SubagentEdit(current.revision, "generic", value))
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        toaster.show(context.getString(R.string.collab_save_failed), type = ToastType.Error)
                    } finally {
                        savingGeneric = false
                    }
                }
            },
        ) { Text(stringResource(R.string.dispatch_generic)) }
        item(
            headlineContent = {
                Text(stringResource(R.string.assistant_page_local_tools_javascript_engine_title))
            },
            supportingContent = {
                Text(stringResource(R.string.assistant_page_local_tools_javascript_engine_desc))
            },
            trailingContent = {
                Switch(
                    contentDescription = stringResource(R.string.assistant_page_local_tools_javascript_engine_title),
                    checked = assistant.localTools.contains(LocalToolOption.JavascriptEngine),
                    onCheckedChange = { toggleLocalTool(LocalToolOption.JavascriptEngine, it) }
                )
            }
        )
        item(
            headlineContent = {
                Text(stringResource(R.string.assistant_page_local_tools_manage_context_title))
            },
            supportingContent = {
                Text(stringResource(R.string.assistant_page_local_tools_manage_context_desc))
            },
            trailingContent = {
                Switch(
                    contentDescription = stringResource(R.string.assistant_page_local_tools_manage_context_title),
                    checked = assistant.localTools.contains(LocalToolOption.ManageContext),
                    onCheckedChange = { toggleLocalTool(LocalToolOption.ManageContext, it) }
                )
            }
        )
        item(
            headlineContent = {
                Text(stringResource(R.string.assistant_page_local_tools_follow_context_edits_title))
            },
            supportingContent = {
                Text(stringResource(R.string.assistant_page_local_tools_follow_context_edits_desc))
            },
            trailingContent = {
                Switch(
                    contentDescription = stringResource(R.string.assistant_page_local_tools_follow_context_edits_title),
                    checked = assistant.followContextEdits,
                    onCheckedChange = { onUpdate(assistant.copy(followContextEdits = it)) }
                )
            }
        )
        item(
            headlineContent = {
                Text(stringResource(R.string.assistant_page_local_tools_time_info_title))
            },
            supportingContent = {
                Text(stringResource(R.string.assistant_page_local_tools_time_info_desc))
            },
            trailingContent = {
                Switch(
                    contentDescription = stringResource(R.string.assistant_page_local_tools_time_info_title),
                    checked = assistant.localTools.contains(LocalToolOption.TimeInfo),
                    onCheckedChange = { toggleLocalTool(LocalToolOption.TimeInfo, it) }
                )
            }
        )
        item(
            headlineContent = {
                Text(stringResource(R.string.assistant_page_local_tools_clipboard_title))
            },
            supportingContent = {
                Text(stringResource(R.string.assistant_page_local_tools_clipboard_desc))
            },
            trailingContent = {
                Switch(
                    contentDescription = stringResource(R.string.assistant_page_local_tools_clipboard_title),
                    checked = assistant.localTools.contains(LocalToolOption.Clipboard),
                    onCheckedChange = { toggleLocalTool(LocalToolOption.Clipboard, it) }
                )
            }
        )
        item(
            headlineContent = {
                Text(stringResource(R.string.assistant_page_local_tools_tts_title))
            },
            supportingContent = {
                Text(stringResource(R.string.assistant_page_local_tools_tts_desc))
            },
            trailingContent = {
                Switch(
                    contentDescription = stringResource(R.string.assistant_page_local_tools_tts_title),
                    checked = assistant.localTools.contains(LocalToolOption.Tts),
                    onCheckedChange = { toggleLocalTool(LocalToolOption.Tts, it) }
                )
            }
        )
        item(
            headlineContent = {
                Text(stringResource(R.string.assistant_page_local_tools_ask_user_title))
            },
            supportingContent = {
                Text(stringResource(R.string.assistant_page_local_tools_ask_user_desc))
            },
            trailingContent = {
                Switch(
                    contentDescription = stringResource(R.string.assistant_page_local_tools_ask_user_title),
                    checked = assistant.localTools.contains(LocalToolOption.AskUser),
                    onCheckedChange = { toggleLocalTool(LocalToolOption.AskUser, it) }
                )
            }
        )
        item(
            headlineContent = {
                Text(stringResource(R.string.assistant_page_local_tools_screen_time_title))
            },
            supportingContent = {
                Text(stringResource(R.string.assistant_page_local_tools_screen_time_desc))
            },
            trailingContent = {
                Switch(
                    contentDescription = stringResource(R.string.assistant_page_local_tools_screen_time_title),
                    checked = assistant.localTools.contains(LocalToolOption.ScreenTime),
                    onCheckedChange = { toggleLocalTool(LocalToolOption.ScreenTime, it) }
                )
            }
        )
        item(
            headlineContent = {
                Text(stringResource(R.string.assistant_page_local_tools_calendar_title))
            },
            supportingContent = {
                Text(stringResource(R.string.assistant_page_local_tools_calendar_desc))
            },
            trailingContent = {
                Switch(
                    contentDescription = stringResource(R.string.assistant_page_local_tools_calendar_title),
                    checked = assistant.localTools.contains(LocalToolOption.Calendar),
                    onCheckedChange = { toggleLocalTool(LocalToolOption.Calendar, it) }
                )
            }
        )
        item(
            headlineContent = {
                Text(stringResource(R.string.assistant_page_local_tools_chart_display_title))
            },
            supportingContent = {
                Text(stringResource(R.string.assistant_page_local_tools_chart_display_desc))
            },
            trailingContent = {
                Switch(
                    contentDescription = stringResource(R.string.assistant_page_local_tools_chart_display_title),
                    checked = assistant.localTools.contains(LocalToolOption.ChartDisplay),
                    onCheckedChange = { toggleLocalTool(LocalToolOption.ChartDisplay, it) }
                )
            }
        )
        item(
            headlineContent = {
                Text(stringResource(R.string.assistant_page_local_tools_pseudo_io_title))
            },
            supportingContent = {
                Text(stringResource(R.string.assistant_page_local_tools_pseudo_io_desc))
            },
            trailingContent = {
                Switch(
                    contentDescription = stringResource(R.string.assistant_page_local_tools_pseudo_io_title),
                    checked = assistant.localTools.contains(LocalToolOption.PseudoIo),
                    onCheckedChange = { toggleLocalTool(LocalToolOption.PseudoIo, it) }
                )
            }
        )
    }
}

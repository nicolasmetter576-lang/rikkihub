package me.rerere.rikkihub.ui.pages.assistant.detail

import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.DashboardSquare02
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Message02
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Puzzle
import me.rerere.hugeicons.stroke.Wrench01
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import kotlin.uuid.Uuid
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.produceState
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager
import org.koin.compose.koinInject
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.character.PresetPorting
import me.rerere.rikkihub.data.model.promptPreviewText
import me.rerere.rikkihub.data.ai.tools.resolveEnabledSkills
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.allowsGenericSubagent
import me.rerere.rikkihub.data.model.genericDefaultsFor
import me.rerere.rikkihub.data.model.isPlainPromptEntry
import me.rerere.rikkihub.data.model.libraryEnabled
import me.rerere.rikkihub.data.model.regexScripts
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroupCorner
import me.rerere.rikkihub.ui.components.ui.CardGroupDivider
import me.rerere.rikkihub.ui.pages.chat.board.assistantDefaultBoardName
import me.rerere.rikkihub.ui.components.ui.UIAvatar
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.hooks.EditStateContent
import me.rerere.rikkihub.ui.hooks.heroAnimation
import me.rerere.rikkihub.ui.hooks.useEditState
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.ui.theme.amoledOutlineBorder
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

@Composable
fun AssistantDetailPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val privateMemoryCount by vm.privateMemoryCount.collectAsStateWithLifecycle()
    val globalMemoryCount by vm.globalMemoryCount.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val settings = LocalSettings.current
    val workspaces by vm.workspaces.collectAsStateWithLifecycle()
    val skills by vm.skills.collectAsStateWithLifecycle()
    val workspace = workspaces.find { it.id == assistant.workspaceId?.toString() }
    val creator = CreatorAssistantDefinition.isCreator(assistant.id)
    val sharedCliReady = if (assistant.defaultCliAgentId != null && assistant.workspaceId == null) {
        val repository = koinInject<WorkspaceRepository>()
        val runtime by koinInject<WorkspaceRuntimeManager>().sharedRuntimeState.collectAsStateWithLifecycle()
        produceState(false, settings.sharedCliWorkspaceId, runtime, workspaces) {
            value = repository.resolveSharedCliWorkspaceId(settings.sharedCliWorkspaceId) != null
        }.value
    } else false
    val name = assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) }
    val promptPreview = remember(assistant.promptPreset) { assistant.promptPreviewText().take(100) }
    val servers = settings.mcpServers.filter { it.commonOptions.enable && it.id in assistant.mcpServers }
    val extensions = remember(assistant, settings, skills) {
        val fixed = settings.quickMessages.count { it.id in assistant.quickMessageIds } +
            resolveEnabledSkills(assistant.enabledSkills, skills).size
        if (assistant.allowConversationPromptInjection) fixed else {
            val libraryIds = assistant.libraryEntryIds.mapTo(hashSetOf()) { it.toString() }
            fixed + settings.promptLibrary.count { it.identifier in libraryIds && it.libraryEnabled && !it.content.isNullOrBlank() } +
                settings.lorebooks.count { it.enabled && it.id in assistant.lorebookIds } +
                settings.dice.count { it.enabled && it.id in assistant.diceIds }
        }
    }
    val prompts = remember(assistant.promptPreset, assistant.tavernMode) {
        assistant.promptPreset.layout().entries.count {
            it.enabled && it.marker != true && !it.content.isNullOrBlank() && (assistant.tavernMode || it.isPlainPromptEntry)
        }
    }
    val regexes = remember(assistant.promptPreset) { assistant.promptPreset.regexScripts.count { !it.disabled } }
    val defaultChat = remember(assistant.id) {
        Conversation(id = assistant.id, assistantId = assistant.id, messageNodes = emptyList())
    }
    val unavailable = stringResource(R.string.tool_ui_subagent_state_model_unavailable)
    fun modelName(modelId: Uuid?): String {
        val model = settings.findModelById(modelId) ?: return unavailable
        if (model.findProvider(settings.providers)?.enabled != true) return unavailable
        return model.displayName.ifBlank { model.modelId }
    }

    val nameState = useEditState<String> { name ->
        vm.update(assistant.copy(name = name.trim()))
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    var menuOpen by remember { mutableStateOf(false) }
    val exportPreset = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val snapshot = assistant
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val out = context.contentResolver.openOutputStream(uri, "wt") ?: error("Cannot open the file for writing")
                    out.use { it.write(PresetPorting.export(snapshot).toString().toByteArray(Charsets.UTF_8)) }
                }
                toaster.show(context.getString(R.string.character_export_done))
            } catch (e: Exception) {
                toaster.show(e.message ?: context.getString(R.string.assistant_importer_import_failed), type = ToastType.Error)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        UIAvatar(
                            value = assistant.avatar,
                            name = name,
                            onUpdate = { vm.update(assistant.copy(avatar = it)) },
                            modifier = Modifier.size(40.dp).heroAnimation("assistant_${assistant.id}"),
                        )
                        Column(Modifier.weight(1f).clickable { nameState.open(assistant.name) }) {
                            Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (promptPreview.isNotBlank()) {
                                Text(
                                    promptPreview,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                },
                navigationIcon = {
                    BackButton()
                },
                actions = {
                    IconButton(onClick = { menuOpen = true }) { Icon(HugeIcons.MoreVertical, null) }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.assistant_export_preset)) },
                            onClick = {
                                menuOpen = false
                                exportPreset.launch(presetFileName(assistant.name))
                            },
                        )
                    }
                },
                colors = CustomColors.topBarColors,
                expandedHeight = AppTopBarHeight,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor
    ) { innerPadding ->
        val rowCount = if (creator) 8 else 9
        BoxWithConstraints(
            Modifier.padding(innerPadding).padding(horizontal = AppSpacing.sm, vertical = 8.dp)
                .heightIn(max = 54.dp * rowCount).fillMaxSize(),
        ) {
            val inline = maxHeight / rowCount < 44.dp * LocalDensity.current.fontScale
            Surface(
                shape = RoundedCornerShape(CardGroupCorner),
                color = CustomColors.listItemColors.containerColor,
                border = amoledOutlineBorder(),
            ) {
                Column(Modifier.fillMaxSize()) {
                    @Composable
                    fun Link(icon: ImageVector, label: Int, screen: Screen, summary: String) {
                        Row(
                            Modifier.fillMaxWidth().weight(1f).clickable { navController.navigate(screen) }
                                .padding(horizontal = AppSpacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(icon, null, modifier = Modifier.size(21.dp))

                            val content: @Composable () -> Unit = {
                                Text(
                                    stringResource(label),
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    summary,
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (inline) {
                                Row(
                                    Modifier.weight(1f),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) { content() }
                            } else {
                                Column(Modifier.weight(1f)) { content() }
                            }
                            Icon(HugeIcons.ArrowRight01, null, modifier = Modifier.size(18.dp))
                        }
                    }

                    val cli = assistant.defaultCliAgentId?.takeIf { workspace?.remoteEnabled == false || sharedCliReady }
                    val model = modelName(assistant.chatModelId ?: settings.chatModelId)
                    val binding = stringResource(
                        R.string.assistant_detail_workspace,
                        workspace?.name ?: stringResource(R.string.assistant_page_workspace_unbound),
                    )
                    val basic = when {
                        creator -> model
                        cli != null -> "CLI ${CliAgent.find(settings, cli)?.name ?: cli} · $binding · $model"
                        else -> "$model · $binding"
                    }
                    Link(
                        HugeIcons.Settings03, R.string.assistant_page_tab_basic, Screen.AssistantBasic(id),
                        if (assistant.enabled) basic else stringResource(R.string.assistant_page_disabled_tag) + " · " + basic,
                    )
                    CardGroupDivider()
                    val promptSummary = stringResource(R.string.assistant_detail_prompts, prompts, regexes)
                    Link(
                        HugeIcons.Message02, R.string.assistant_page_tab_prompt, Screen.AssistantPrompt(id),
                        if (assistant.tavernMode) stringResource(R.string.assistant_page_tavern_mode) + " · " + promptSummary
                        else promptSummary,
                    )
                    CardGroupDivider()
                    val extensionSummary = stringResource(R.string.assistant_detail_active_count, extensions)
                    Link(
                        HugeIcons.Puzzle, R.string.assistant_page_tab_extensions, Screen.AssistantInjections(id),
                        if (assistant.allowConversationPromptInjection) {
                            extensionSummary + " · " + stringResource(R.string.assistant_detail_per_chat)
                        } else extensionSummary,
                    )
                    CardGroupDivider()
                    Link(
                        HugeIcons.Brain02, R.string.assistant_page_tab_memory, Screen.AssistantMemory(id),
                        when {
                            !assistant.enableMemory -> stringResource(R.string.assistant_detail_memory_off)
                            assistant.useGlobalMemory -> stringResource(R.string.assistant_detail_memory_global, globalMemoryCount)
                            else -> stringResource(R.string.assistant_detail_memory_assistant, privateMemoryCount)
                        },
                    )
                    CardGroupDivider()
                    Link(
                        HugeIcons.DashboardSquare02, R.string.board_assistant_default,
                        Screen.BoardLibrary(assistantId = id), assistantDefaultBoardName(id),
                    )
                    CardGroupDivider()
                    Link(
                        HugeIcons.Code, R.string.assistant_page_tab_request, Screen.AssistantRequest(id),
                        stringResource(
                            R.string.assistant_detail_request,
                            assistant.customHeaders.count { it.name.isNotBlank() },
                            assistant.customBodies.count { it.key.isNotBlank() },
                        ),
                    )
                    CardGroupDivider()
                    Link(
                        HugeIcons.Wrench01, R.string.assistant_page_tab_mcp, Screen.AssistantMcp(id),
                        stringResource(
                            R.string.assistant_detail_mcp, servers.size,
                            servers.sumOf { server -> server.commonOptions.tools.count { it.enable } },
                        ),
                    )
                    CardGroupDivider()
                    Link(
                        HugeIcons.BookOpen01, R.string.assistant_page_tab_local_tools, Screen.AssistantLocalTool(id),
                        stringResource(R.string.assistant_detail_active_count, assistant.localTools.distinct().size),
                    )
                    if (!creator) {
                        CardGroupDivider()
                        val subagentModel = assistant.subagents.genericDefaultsFor(workspace).modelId
                        Link(
                            HugeIcons.Message02, R.string.dispatch_generic, Screen.AssistantGenericSubagent(id),
                            if (defaultChat.allowsGenericSubagent(assistant)) {
                                stringResource(
                                    R.string.assistant_detail_active_model,
                                    if (subagentModel == null) stringResource(R.string.collab_follow_model)
                                    else modelName(Uuid.parseOrNull(subagentModel)),
                                )
                            } else stringResource(R.string.assistant_detail_memory_off),
                        )
                    }
                }
            }
        }
    }

    nameState.EditStateContent { name, onUpdate ->
        AlertDialog(
            onDismissRequest = {
                nameState.dismiss()
            },
            title = {
                Text(stringResource(R.string.assistant_page_name))
            },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = onUpdate,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        nameState.confirm()
                    }
                ) {
                    Text(stringResource(R.string.chat_page_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        nameState.dismiss()
                    }
                ) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }
}

private fun presetFileName(name: String): String {
    val clean = name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().ifEmpty { "preset" }
    return "$clean.json"
}

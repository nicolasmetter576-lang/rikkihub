package me.rerere.rikkihub.ui.pages.assistant.detail

import me.rerere.rikkihub.ui.components.ai.selectionLabel
import me.rerere.rikkihub.ui.components.ai.cliFor
import me.rerere.rikkihub.data.datastore.acceptsSavedSelection
import me.rerere.rikkihub.data.datastore.chatEffort
import me.rerere.rikkihub.ui.theme.Glyph
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.finish
import androidx.compose.ui.graphics.Color
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.MoreVertical
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import me.rerere.rikkihub.ui.context.LocalTablet
import androidx.compose.ui.unit.sp
import kotlin.uuid.Uuid
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.character.PresetPorting
import me.rerere.rikkihub.data.model.promptPreviewText
import me.rerere.rikkihub.data.ai.tools.resolveEnabledSkills
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.model.newChatGenericSubagentEnabled
import me.rerere.rikkihub.data.model.genericDefaultsFor
import me.rerere.rikkihub.data.model.isPlainPromptEntry
import me.rerere.rikkihub.data.model.libraryEnabled
import me.rerere.rikkihub.data.model.regexScripts
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroupDivider
import me.rerere.rikkihub.ui.components.ui.CardGroupDividerThickness
import me.rerere.rikkihub.ui.pages.chat.board.assistantDefaultBoardName
import me.rerere.rikkihub.ui.components.ui.UIAvatar
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.hooks.EditStateContent
import me.rerere.rikkihub.ui.hooks.heroAnimation
import me.rerere.rikkihub.ui.hooks.useEditState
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
    val sharedCliReady = if (assistant.defaultCliAgentId != null && assistant.workspaceId == null) {
        val repository = koinInject<WorkspaceRepository>()
        val runtime by koinInject<WorkspaceRuntimeManager>().sharedRuntimeState.collectAsStateWithLifecycle()
        produceState(false, settings.sharedCliWorkspaceId, runtime, workspaces) {
            value = repository.resolveSharedCliWorkspaceId(settings.sharedCliWorkspaceId) != null
        }.value
    } else false
    val name = assistant.name.ifBlank { stringResource(assistantNameFallback(assistant.id)) }
    val promptPreview = remember(assistant.promptPreset) {
        val prompt = assistant.promptPreviewText()
        val preview = prompt.take(100).trim().replace(Regex("\\s+"), " ")
        if (prompt.length > 100) "$preview…" else preview
    }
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
    val unavailable = stringResource(R.string.tool_ui_subagent_state_model_unavailable)
    @Composable fun modelName(modelId: Uuid?, effort: String?): String {
        val model = settings.findModelById(modelId) ?: return unavailable
        if (!model.findProvider(settings.providers).acceptsSavedSelection) return unavailable
        return model.selectionLabel(settings.providers, effort)
    }

    val nameState = useEditState<String> { name ->
        vm.update(assistant.copy(name = name.trim()))
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    var menuOpen by remember { mutableStateOf(false) }
    var includeLocal by androidx.compose.runtime.saveable.rememberSaveable(assistant.id) { mutableStateOf(false) }
    val exportPreset = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val snapshot = assistant
        val personal = includeLocal
        scope.launch {
            try {
                var removed = false
                withContext(Dispatchers.IO) {
                    val out = context.contentResolver.openOutputStream(uri, "wt") ?: error("Cannot open the file for writing")
                    val data = if (personal) PresetPorting.personalCopy(snapshot) else PresetPorting.export(snapshot) { removed = true }
                    out.bufferedWriter().use { it.write(data.toString()) }
                }
                toaster.show(context.getString(
                    if (removed) R.string.tavern_shared_without_connection else R.string.character_export_done
                ))
            } catch (e: Exception) {
                toaster.show(e.message ?: context.getString(R.string.assistant_importer_import_failed), type = ToastType.Error)
            }
        }
    }

    Scaffold(
        topBar = {
            AppTopBar(
                title = {},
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
                                includeLocal = false
                                exportPreset.launch(presetFileName(assistant.name))
                            },
                        )
                        val hasPrivate = remember(assistant.promptPreset.extra, assistant.localPresetFields) {
                            assistant.localPresetFields.isNotEmpty() ||
                                PresetPorting.forSharing(assistant.promptPreset.extra) !== assistant.promptPreset.extra
                        }
                        if (hasPrivate) DropdownMenuItem(
                            text = { Text(stringResource(R.string.tavern_export_private_copy)) },
                            onClick = {
                                menuOpen = false
                                includeLocal = true
                                exportPreset.launch("private-" + presetFileName(assistant.name))
                            },
                        )
                    }
                },
            )
        },
        containerColor = LocalFinishes.current.linen
    ) { innerPadding ->
        val itemCount = 9
        BoxWithConstraints(
            Modifier.padding(innerPadding).padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs).fillMaxSize(),
        ) {
            val density = LocalDensity.current
            val face = LocalFinishes.current
            val tablet = LocalTablet.current?.enabled == true
            val paired = tablet && maxWidth >= 492.dp * density.fontScale.coerceIn(1f, 1.3f) && maxHeight >= 400.dp
            val rowCount = if (paired) (itemCount + 1) / 2 else itemCount
            val dividers = if (paired) 0.dp else CardGroupDividerThickness * (rowCount - 1)
            val sideBySide = !paired && maxWidth > maxHeight && maxHeight < 54.dp * rowCount + 120.dp
            val profileWidth = if (sideBySide) minOf(maxWidth / 3, 260.dp) else maxWidth
            // Reserve the option rows first, including the dividers between them.
            val profileLimit = if (sideBySide) maxHeight else maxOf(maxHeight * .22f, maxHeight - 44.dp * rowCount - dividers)
            val compact = profileLimit < with(density) { 168.sp.toDp() }
            val titleStyle = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall
            val previewStyle = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium
            val gap = if (compact) AppSpacing.xxs else AppSpacing.xs
            val nameHeight = with(density) { titleStyle.lineHeight.toDp() }
            val lineHeight = with(density) { previewStyle.lineHeight.toDp() }
            val previewLines = when {
                promptPreview.isBlank() || profileLimit < nameHeight + lineHeight + 64.dp -> 0
                compact -> 1
                else -> 2
            }
            val textHeight = nameHeight + lineHeight * previewLines + gap * 3
            val avatarSize = minOf(profileWidth * .4f, 144.dp, profileLimit - textHeight).coerceAtLeast(48.dp)
            val profileHeight = avatarSize + textHeight
            Column(
                modifier = Modifier.width(profileWidth).align(if (sideBySide) Alignment.CenterStart else Alignment.TopCenter),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                UIAvatar(
                    value = assistant.avatar,
                    name = name,
                    size = avatarSize,
                    onUpdate = { vm.update(assistant.copy(avatar = it)) },
                    modifier = if (tablet) Modifier else Modifier.heroAnimation("assistant_${assistant.id}"),
                )
                Column(
                    modifier = Modifier.fillMaxWidth().clickable { nameState.open(assistant.name) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        name, style = titleStyle, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (previewLines > 0) {
                        Text(
                            promptPreview, style = previewStyle, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = previewLines, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                        )
                    }
                }
            }
            val optionsTop = when {
                sideBySide -> 0.dp
                paired -> profileHeight + (maxHeight - profileHeight - 54.dp * rowCount).coerceIn(0.dp, 24.dp)
                else -> profileHeight
            }
            val maxRowHeight = if (paired) 62.dp else 54.dp
            val optionsHeight = minOf(maxHeight - optionsTop, maxRowHeight * rowCount)
            val inline = !paired && (optionsHeight - dividers) / rowCount < 44.dp * density.fontScale
            val line = with(density) { MaterialTheme.typography.bodyMedium.lineHeight.toDp() }
            val minimumRow = if (paired) line + with(density) { 16.sp.toDp() } + 8.dp else maxOf(26.dp, line)
            val minimumHeight = minimumRow * rowCount + dividers
            val options = if (optionsHeight < minimumHeight) {
                Modifier.verticalScroll(rememberScrollState()).height(minimumHeight)
            } else Modifier.fillMaxSize()
            Surface(
                modifier = Modifier.padding(start = if (sideBySide) profileWidth + AppSpacing.sm else 0.dp, top = optionsTop)
                    .heightIn(max = maxRowHeight * rowCount),
                shape = MaterialTheme.shapes.medium,
                color = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = amoledOutlineBorder(),
            ) {
                Column(options.finish(face.group, MaterialTheme.shapes.medium, rim = face.rim, light = face.light)) {
                    val links: @Composable () -> Unit = {
                        @Composable
                        fun Link(icon: Glyph, screen: Screen, summary: String) {
                            Row(
                                Modifier.fillMaxWidth().weight(1f).clickable { navController.navigate(screen) }
                                    .padding(horizontal = AppSpacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                GlyphIcon(icon, null, size = 26.dp)

                                val content: @Composable () -> Unit = {
                                    Text(
                                        stringResource(icon.label),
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
                        val model = modelName(assistant.chatModelId ?: settings.chatModelId, settings.chatEffort(assistant))
                        val workspaceSummary = when {
                            workspace == null -> stringResource(R.string.assistant_page_workspace_unbound)
                            assistant.extraWorkspaceIds.isNotEmpty() -> stringResource(
                                R.string.workspace_bound_more,
                                workspace.name,
                                assistant.extraWorkspaceIds.size,
                            )
                            else -> workspace.name
                        }
                        val binding = stringResource(R.string.assistant_detail_workspace, workspaceSummary)
                        val basic = if (cli != null) {
                            "CLI ${CliAgent.find(settings, cli)?.name ?: cli} · $binding · $model"
                        } else "$model · $binding"
                        Link(
                            Glyphs.AssistantBasic, Screen.AssistantBasic(id),
                            if (assistant.enabled) basic else stringResource(R.string.assistant_page_disabled_tag) + " · " + basic,
                        )
                        if (!paired) CardGroupDivider()
                        val promptSummary = stringResource(R.string.assistant_detail_prompts, prompts, regexes)
                        Link(
                            Glyphs.AssistantPrompt, Screen.AssistantPrompt(id),
                            if (assistant.tavernMode) stringResource(R.string.assistant_page_tavern_mode) + " · " + promptSummary
                            else promptSummary,
                        )
                        if (!paired) CardGroupDivider()
                        val extensionSummary = stringResource(R.string.assistant_detail_active_count, extensions)
                        Link(
                            Glyphs.AssistantExtensions, Screen.AssistantInjections(id),
                            if (assistant.allowConversationPromptInjection) {
                                extensionSummary + " · " + stringResource(R.string.assistant_detail_per_chat)
                            } else extensionSummary,
                        )
                        if (!paired) CardGroupDivider()
                        Link(
                            Glyphs.AssistantMemory, Screen.AssistantMemory(id),
                            when {
                                !assistant.enableMemory -> stringResource(R.string.assistant_detail_memory_off)
                                assistant.useGlobalMemory -> stringResource(R.string.assistant_detail_memory_global, globalMemoryCount)
                                else -> stringResource(R.string.assistant_detail_memory_assistant, privateMemoryCount)
                            },
                        )
                        if (!paired) CardGroupDivider()
                        Link(
                            Glyphs.AssistantBoard,
                            Screen.BoardLibrary(assistantId = id), assistantDefaultBoardName(id),
                        )
                        if (!paired) CardGroupDivider()
                        Link(
                            Glyphs.AssistantRequest, Screen.AssistantRequest(id),
                            if (settings.providers.cliFor(assistant.chatModelId ?: settings.chatModelId) != null)
                                stringResource(R.string.agy_parameters)
                            else stringResource(
                                R.string.assistant_detail_request,
                                assistant.customHeaders.count { it.name.isNotBlank() },
                                assistant.customBodies.count { it.key.isNotBlank() },
                            ),
                        )
                        if (!paired) CardGroupDivider()
                        Link(
                            Glyphs.AssistantMcp, Screen.AssistantMcp(id),
                            stringResource(
                                R.string.assistant_detail_mcp, servers.size,
                                servers.sumOf { server -> server.commonOptions.tools.count { it.enable } },
                            ),
                        )
                        if (!paired) CardGroupDivider()
                        val genericEnabled = assistant.newChatGenericSubagentEnabled()
                        Link(
                            Glyphs.AssistantTools, Screen.AssistantLocalTool(id),
                            stringResource(R.string.assistant_detail_active_count, assistant.localTools.distinct().size + if (genericEnabled) 1 else 0),
                        )
                        if (!paired) CardGroupDivider()
                        val subagentModel = assistant.subagents.genericDefaultsFor(workspace).modelId
                        Link(
                            Glyphs.AssistantSpecialists, Screen.AssistantGenericSubagent(id),
                            if (genericEnabled) {
                                stringResource(
                                    R.string.assistant_detail_active_model,
                                    if (subagentModel == null) stringResource(R.string.collab_follow_model)
                                    else modelName(Uuid.parseOrNull(subagentModel), assistant.subagents.genericDefaultsFor(workspace).cliEffort),
                                )
                            } else stringResource(R.string.assistant_detail_memory_off),
                        )
                    }
                    if (paired) {
                        Layout(content = links, modifier = Modifier.fillMaxSize()) { items, limits ->
                            val width = limits.maxWidth / 2
                            val height = limits.maxHeight / rowCount
                            val cells = items.map { it.measure(Constraints.fixed(width, height)) }
                            layout(limits.maxWidth, limits.maxHeight) {
                                cells.forEachIndexed { index, cell ->
                                    cell.placeRelative(index % 2 * width, index / 2 * height)
                                }
                            }
                        }
                    } else links()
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

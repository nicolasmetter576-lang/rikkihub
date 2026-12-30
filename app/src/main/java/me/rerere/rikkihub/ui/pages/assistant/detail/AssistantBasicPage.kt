package me.rerere.rikkihub.ui.pages.assistant.detail

import me.rerere.rikkihub.ui.components.ai.CliParameters
import me.rerere.rikkihub.ui.components.ai.cliFor
import me.rerere.rikkihub.data.datastore.chatEffort
import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Scaffold
import me.rerere.rikkihub.ui.components.ui.Slider
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.provider.ModelType
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPermissionMode
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.workspaceIds
import me.rerere.rikkihub.ui.components.ai.AssistantCardConfigDialog
import me.rerere.rikkihub.ui.components.ai.ModelSelector
import me.rerere.rikkihub.ui.components.ai.WorkspaceSelectSheet
import me.rerere.rikkihub.ui.components.ai.assistantCardSummary
import me.rerere.rikkihub.ui.components.ai.ReasoningButton
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.FormItem
import me.rerere.rikkihub.ui.components.ui.TagsInput
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.hooks.WorkspaceSelection
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.ui.pages.chat.CollaborationSheet
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.choosesMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.rikkihub.ui.pages.chat.label
import me.rerere.rikkihub.ui.pages.chat.rememberSpecialistLibrary
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.toFixed
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf
import kotlin.math.roundToInt
import kotlin.uuid.Uuid
import me.rerere.rikkihub.data.model.Tag as DataTag
import me.rerere.rikkihub.ui.theme.AppSpacing

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AssistantBasicPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val settings by vm.settings.collectAsStateWithLifecycle()
    val assistant = settings.getAssistantById(Uuid.parse(id)) ?: return
    val providers by vm.providers.collectAsStateWithLifecycle()
    val tags by vm.tags.collectAsStateWithLifecycle()
    val workspaces by vm.workspaces.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            AppTopBar(
                title = {
                    Text(stringResource(R.string.assistant_page_tab_basic))
                },
                navigationIcon = {
                    BackButton()
                },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { innerPadding ->
        AssistantBasicContent(
            innerPadding = innerPadding,
            assistant = assistant,
            providers = providers,
            tags = tags,
            workspaces = workspaces,
            onUpdate = { vm.update(it, assistant) },
            bindingId = settings.workspaceBinding(assistant.id),
            vm = vm
        )
    }
}

@Composable
internal fun AssistantBasicContent(
    innerPadding: PaddingValues,
    assistant: Assistant,
    providers: List<me.rerere.ai.provider.ProviderSetting>,
    tags: List<DataTag>,
    workspaces: List<WorkspaceEntity>,
    onUpdate: (Assistant) -> Unit,
    vm: AssistantDetailVM,
    bindingId: String,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val activeId = assistant.chatModelId ?: settings.chatModelId
    val cli = providers.cliFor(activeId)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = AppSpacing.sm)
            .padding(innerPadding)
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Card(
            colors = CustomColors.cardColorsOnSurfaceContainer
        ) {
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = {
                    Text(stringResource(R.string.assistant_page_enabled))
                },
                description = {
                    Text(stringResource(R.string.assistant_page_enabled_desc))
                },
                tail = {
                    Switch(
                        contentDescription = stringResource(R.string.assistant_page_enabled),
                        checked = assistant.enabled,
                        onCheckedChange = { onUpdate(assistant.copy(enabled = it)) }
                    )
                }
            )

            HorizontalDivider()
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = {
                    Text(stringResource(R.string.assistant_page_chat_model))
                },
                description = {
                    Text(stringResource(R.string.assistant_page_chat_model_desc))
                },
                content = {
                    ModelSelector(
                        modelId = if (cli == null) assistant.chatModelId else activeId,
                        providers = providers,
                        type = ModelType.CHAT,
                        currentCliEffort = settings.chatEffort(assistant),
                        onSelectWithEffort = { model, effort ->
                            onUpdate(assistant.copy(chatModelId = model.id, chatCliEffort = effort))
                        },
                    )
                }
            )

            var showCollaboration by remember(assistant.id) { mutableStateOf(false) }
            HorizontalDivider()
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = { Text(stringResource(R.string.collab_title)) },
                description = { Text(stringResource(R.string.collab_default_scope)) },
                tail = {
                    TextButton(onClick = { showCollaboration = true }) {
                        Text(assistant.collaboration?.takeIf { it.choosesMode }?.mode?.label ?: stringResource(R.string.collab_auto_mode))
                    }
                },
            )
            if (showCollaboration) {
                val library by rememberSpecialistLibrary()
                CollaborationSheet(
                    assistant = assistant,
                    library = library,
                    onDismiss = { showCollaboration = false },
                    onSave = { value, displayed, chooseMode ->
                        vm.updateCollaboration(assistant, value, displayed, chooseMode)
                    },
                )
            }

            HorizontalDivider()

            FormItem(
                label = {
                    Text(stringResource(R.string.assistant_page_tags))
                },
                modifier = Modifier.padding(8.dp),
            ) {
                TagsInput(
                    value = assistant.tags,
                    tags = tags,
                    onValueChange = { tagIds, tagList ->
                        vm.updateTags(tagIds, tagList)
                    },
                )
            }

            HorizontalDivider()

            var showWorkspaceSheet by remember(assistant.id) { mutableStateOf(false) }
            val navController = LocalNavController.current
            val pendingWorkspace = WorkspaceSelection.pendingFor(assistant.id)
            val displayedWorkspaceIds = pendingWorkspace?.workspaceIds ?: assistant.workspaceIds
            val primaryWorkspace = displayedWorkspaceIds.firstOrNull()?.let { id ->
                workspaces.find { it.id == id.toString() }
            }
            val extraCount = (displayedWorkspaceIds.size - 1).coerceAtLeast(0)
            val workspaceSummary = when {
                pendingWorkspace != null -> {
                    if (primaryWorkspace == null) stringResource(R.string.workspace_binding_updating)
                    else {
                        val label = if (extraCount > 0) {
                            stringResource(R.string.workspace_bound_more, primaryWorkspace.name, extraCount)
                        } else primaryWorkspace.name
                        stringResource(R.string.workspace_binding_progress, label)
                    }
                }
                displayedWorkspaceIds.isEmpty() -> stringResource(R.string.workspace_no_binding)
                else -> {
                    val primaryName = primaryWorkspace?.name ?: stringResource(R.string.workspace_binding_updating)
                    if (extraCount > 0) {
                        stringResource(R.string.workspace_bound_more, primaryName, extraCount)
                    } else primaryName
                }
            }
            FormItem(
                label = {
                    Text(stringResource(R.string.assistant_page_workspace))
                },
                description = {
                    Text(stringResource(R.string.assistant_page_workspace_desc))
                },
                tail = {
                    TextButton(onClick = { showWorkspaceSheet = true }) {
                        Text(
                            text = workspaceSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                modifier = Modifier
                    .clickable { showWorkspaceSheet = true }
                    .padding(8.dp),
            )
            if (showWorkspaceSheet) {
                WorkspaceSelectSheet(
                    selectedWorkspaceIds = displayedWorkspaceIds,
                    workspaces = workspaces,
                    onChangeWorkspaces = { ids ->
                        vm.changeWorkspaces(assistant, bindingId, ids)
                    },
                    onManage = {
                        showWorkspaceSheet = false
                        navController.navigate(Screen.Workspaces)
                    },
                    onDismiss = { showWorkspaceSheet = false },
                )
            }

            val defaultCliId = assistant.defaultCliAgentId
            val settings = LocalSettings.current
            if (defaultCliId != null) {
                val agentName = remember(defaultCliId, settings.customCliAgents) {
                    CliAgent.find(settings, defaultCliId)?.name ?: defaultCliId
                }
                HorizontalDivider()
                FormItem(
                    modifier = Modifier.padding(8.dp),
                    label = { Text(stringResource(R.string.cli_title)) },
                    description = {
                        Text(agentName)
                        if (assistant.workspaceId != null || !settings.sharedCliWorkspaceId.isNullOrBlank()) {
                            Text(stringResource(R.string.cli_assistant_default_banner))
                        }
                    },
                    tail = {
                        TextButton(
                            onClick = {
                                onUpdate(
                                    assistant.copy(
                                        defaultCliAgentId = null,
                                        defaultCliPermissionMode = null,
                                    )
                                )
                            },
                        ) {
                            Text(stringResource(R.string.cli_assistant_default_clear))
                        }
                    },
                )
                FormItem(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    label = { Text(stringResource(R.string.cli_permission)) },
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CliChoiceChip(
                            label = stringResource(R.string.cli_permission_follow_global),
                            selected = assistant.defaultCliPermissionMode == null,
                            onClick = { onUpdate(assistant.copy(defaultCliPermissionMode = null)) },
                        )
                        CliChoiceChip(
                            label = stringResource(R.string.cli_permission_ask),
                            selected = assistant.defaultCliPermissionMode == CliPermissionMode.ASK,
                            onClick = { onUpdate(assistant.copy(defaultCliPermissionMode = CliPermissionMode.ASK)) },
                        )
                        CliChoiceChip(
                            label = stringResource(R.string.cli_permission_auto),
                            selected = assistant.defaultCliPermissionMode == CliPermissionMode.AUTO,
                            onClick = { onUpdate(assistant.copy(defaultCliPermissionMode = CliPermissionMode.AUTO)) },
                        )
                    }
                }
            }

            HorizontalDivider()

            FormItem(
                modifier = Modifier.padding(8.dp),
                label = {
                    Text(stringResource(R.string.assistant_page_use_assistant_avatar))
                },
                description = {
                    Text(stringResource(R.string.assistant_page_use_assistant_avatar_desc))
                },
                tail = {
                    Switch(
                        contentDescription = stringResource(R.string.assistant_page_use_assistant_avatar),
                        checked = assistant.useAssistantAvatar,
                        onCheckedChange = {
                            onUpdate(
                                assistant.copy(
                                    useAssistantAvatar = it
                                )
                            )
                        }
                    )
                }
            )

            HorizontalDivider()

            var showCardConfigDialog by remember { mutableStateOf(false) }
            val summary = assistantCardSummary(assistant)
                .ifEmpty { stringResource(R.string.assistant_page_card_note_placeholder) }
            FormItem(
                modifier = Modifier
                    .clickable { showCardConfigDialog = true }
                    .padding(8.dp),
                label = {
                    Text(stringResource(R.string.assistant_page_card_settings))
                },
                description = {
                    Text(
                        text = summary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
            if (showCardConfigDialog) {
                AssistantCardConfigDialog(
                    assistant = assistant,
                    autoExpanded = false,
                    onDismiss = { showCardConfigDialog = false },
                    onSave = { note, cardWide ->
                        onUpdate(assistant.copy(cardNote = note, cardWide = cardWide))
                        showCardConfigDialog = false
                    },
                )
            }
        }

        Card(
            colors = CustomColors.cardColorsOnSurfaceContainer
        ) {
            if (cli != null) {
                Column(Modifier.padding(12.dp)) {
                    CliParameters(cli, activeId, settings.chatEffort(assistant)) { effort ->
                        onUpdate(assistant.copy(chatModelId = activeId, chatCliEffort = effort))
                    }
                }
            } else {
                FormItem(
                    modifier = Modifier.padding(8.dp),
                    label = {
                        Text(stringResource(R.string.assistant_page_thinking_budget))
                    },
                    tail = {
                        ReasoningButton(
                            reasoningLevel = assistant.reasoningLevel,
                            onUpdateReasoningLevel = { level ->
                                onUpdate(assistant.copy(reasoningLevel = level))
                            }
                        )
                    }
                )
            }
            HorizontalDivider()
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = {
                    Text(stringResource(R.string.assistant_page_stream_output))
                },
                description = {
                    Text(stringResource(R.string.assistant_page_stream_output_desc))
                },
                tail = {
                    Switch(
                        contentDescription = stringResource(R.string.assistant_page_stream_output),
                        checked = assistant.streamOutput,
                        onCheckedChange = {
                            onUpdate(
                                assistant.copy(
                                    streamOutput = it
                                )
                            )
                        }
                    )
                }
            )
            HorizontalDivider()
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = {
                    Text(stringResource(R.string.assistant_page_message_title))
                },
                description = {
                    Text(stringResource(R.string.assistant_page_message_title_desc))
                },
                tail = {
                    Switch(
                        contentDescription = stringResource(R.string.assistant_page_message_title),
                        checked = assistant.enableMessageTitle,
                        onCheckedChange = { onUpdate(assistant.copy(enableMessageTitle = it)) }
                    )
                }
            )
            HorizontalDivider()
            val generation = assistant.collaboration?.over(CollaborationConfig()) ?: CollaborationConfig()
            val scope = rememberCoroutineScope()
            var savingContinuation by remember(assistant.id) { mutableStateOf(false) }
            var continuationFailed by remember(assistant.id) { mutableStateOf(false) }
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = { Text(stringResource(R.string.work_continue)) },
                tail = {
                    Switch(
                        contentDescription = stringResource(R.string.work_continue),
                        checked = generation.autoContinue,
                        enabled = !savingContinuation,
                        onCheckedChange = { enabled ->
                            savingContinuation = true
                            continuationFailed = false
                            scope.launch {
                                try {
                                    vm.updateCollaboration(assistant, generation.copy(autoContinue = enabled), generation)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    continuationFailed = true
                                } finally {
                                    savingContinuation = false
                                }
                            }
                        },
                    )
                },
            )
            if (continuationFailed) Text(stringResource(R.string.collab_save_failed), color = MaterialTheme.colorScheme.error)
            if (cli == null) {
                HorizontalDivider()
                FormItem(
                    modifier = Modifier.padding(8.dp),
                    label = {
                        Text(stringResource(R.string.assistant_page_max_tokens))
                    },
                    tail = {
                        var maxTokensInput by remember(assistant.id, assistant.maxTokens) {
                            mutableStateOf(assistant.maxTokens?.toString() ?: "")
                        }
                        val focusManager = LocalFocusManager.current

                        fun commitMaxTokens() {
                            val tokens = if (maxTokensInput.isBlank()) {
                                null
                            } else {
                                maxTokensInput.toIntOrNull()?.takeIf { it > 0 }
                            }
                            maxTokensInput = tokens?.toString() ?: maxTokensInput.ifBlank { "" }
                            if (tokens != assistant.maxTokens) {
                                onUpdate(assistant.copy(maxTokens = tokens))
                            }
                        }

                        OutlinedTextField(
                            value = maxTokensInput,
                            onValueChange = { text ->
                                if (text.isEmpty() || text.all(Char::isDigit)) {
                                    maxTokensInput = text
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth(0.33f)
                                .onFocusChanged { focusState ->
                                    if (!focusState.isFocused) {
                                        commitMaxTokens()
                                    }
                                },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Number,
                                imeAction = ImeAction.Done
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    commitMaxTokens()
                                    focusManager.clearFocus()
                                }
                            ),
                            singleLine = true,
                            placeholder = {
                                Text(stringResource(R.string.assistant_page_max_tokens_no_limit))
                            },
                        )
                    }
                )
                HorizontalDivider()
                FormItem(
                    modifier = Modifier.padding(8.dp),
                    label = {
                        Text(stringResource(R.string.assistant_page_temperature))
                    },
                    description = {
                        Text(
                            text = buildAnnotatedString {
                                append(stringResource(R.string.assistant_page_temperature_warning))
                            }
                        )
                    },
                    tail = {
                        Switch(
                            contentDescription = stringResource(R.string.assistant_page_temperature),
                            checked = assistant.temperature != null,
                            onCheckedChange = { enabled ->
                                onUpdate(
                                    assistant.copy(
                                        temperature = if (enabled) 1.0f else null
                                    )
                                )
                            }
                        )
                    }
                ) {
                    if (assistant.temperature != null) {
                        var temperatureInput by remember(assistant.id, assistant.temperature) {
                            mutableStateOf(assistant.temperature.toString())
                        }
                        val temperatureValue = temperatureInput.toFloatOrNull()
                        val focusManager = LocalFocusManager.current

                        fun commitTemperature() {
                            val value = temperatureInput.toFloatOrNull()?.takeIf { it in 0f..2f }
                            if (value == null) {
                                temperatureInput = assistant.temperature.toString()
                                return
                            }
                            temperatureInput = value.toString()
                            if (value != assistant.temperature) {
                                onUpdate(assistant.copy(temperature = value))
                            }
                        }

                        OutlinedTextField(
                            value = temperatureInput,
                            onValueChange = { value ->
                                temperatureInput = value
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .onFocusChanged { focusState ->
                                    if (!focusState.isFocused) {
                                        commitTemperature()
                                    }
                                },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Decimal,
                                imeAction = ImeAction.Done
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    commitTemperature()
                                    focusManager.clearFocus()
                                }
                            ),
                            singleLine = true,
                            isError = temperatureValue == null || temperatureValue !in 0f..2f,
                            supportingText = {
                                Text("0 - 2")
                            }
                        )
                    }
                }
                HorizontalDivider()
                FormItem(
                    modifier = Modifier.padding(8.dp),
                    label = {
                        Text(stringResource(R.string.assistant_page_top_p))
                    },
                    description = {
                        Text(
                            text = buildAnnotatedString {
                                append(stringResource(R.string.assistant_page_top_p_warning))
                            }
                        )
                    },
                    tail = {
                        Switch(
                            contentDescription = stringResource(R.string.assistant_page_top_p),
                            checked = assistant.topP != null,
                            onCheckedChange = { enabled ->
                                onUpdate(
                                    assistant.copy(
                                        topP = if (enabled) 1.0f else null
                                    )
                                )
                            }
                        )
                    }
                ) {
                    assistant.topP?.let { topP ->
                        var topPInput by remember(assistant.id, topP) {
                            mutableStateOf(topP.toString())
                        }
                        val topPValue = topPInput.toFloatOrNull()
                        val focusManager = LocalFocusManager.current

                        fun commitTopP() {
                            val value = topPInput.toFloatOrNull()?.takeIf { it in 0f..1f }
                            if (value == null) {
                                topPInput = topP.toString()
                                return
                            }
                            topPInput = value.toString()
                            if (value != topP) {
                                onUpdate(assistant.copy(topP = value))
                            }
                        }

                        OutlinedTextField(
                            value = topPInput,
                            onValueChange = { value ->
                                topPInput = value
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .onFocusChanged { focusState ->
                                    if (!focusState.isFocused) {
                                        commitTopP()
                                    }
                                },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Decimal,
                                imeAction = ImeAction.Done
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    commitTopP()
                                    focusManager.clearFocus()
                                }
                            ),
                            singleLine = true,
                            isError = topPValue == null || topPValue !in 0f..1f,
                            supportingText = {
                                Text("0 - 1")
                            }
                        )
                    }
                }
                HorizontalDivider()
                SamplingExtras(assistant = assistant, onUpdate = onUpdate)
            }
            HorizontalDivider()
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = {
                    Text(stringResource(R.string.assistant_page_context_message_limit))
                },
                description = {
                    Text(
                        text = stringResource(R.string.assistant_page_context_message_limit_desc),
                    )
                }
            ) {
                var contextMessageLimitInput by remember(
                    assistant.id,
                    assistant.contextMessageLimit
                ) {
                    mutableStateOf(assistant.contextMessageLimit.toString())
                }
                var contextMessageLimitFocused by remember(assistant.id) {
                    mutableStateOf(false)
                }
                val focusManager = LocalFocusManager.current

                fun commitContextMessageLimit() {
                    val value = contextMessageLimitInput.toIntOrNull()
                    if (value == null) {
                        contextMessageLimitInput = assistant.contextMessageLimit.toString()
                        return
                    }

                    contextMessageLimitInput = value.toString()
                    if (value != assistant.contextMessageLimit) {
                        onUpdate(assistant.copy(contextMessageLimit = value))
                    }
                }

                OutlinedTextField(
                    value = contextMessageLimitInput,
                    onValueChange = { input ->
                        if (input.all(Char::isDigit) &&
                            (input.isEmpty() || input.toIntOrNull() != null)
                        ) {
                            contextMessageLimitInput = input
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { focusState ->
                            if (contextMessageLimitFocused && !focusState.isFocused) {
                                commitContextMessageLimit()
                            }
                            contextMessageLimitFocused = focusState.isFocused
                        },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { focusManager.clearFocus() }
                    ),
                    singleLine = true,
                    supportingText = {
                        Text(
                            stringResource(R.string.assistant_page_context_message_limit_hint)
                        )
                    }
                )

                if (assistant.contextMessageLimit > 0) {
                    Text(
                        text = stringResource(R.string.assistant_page_context_message_limit_warning),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        Card(
            colors = CustomColors.cardColorsOnSurfaceContainer
        ) {
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = {
                    Text(stringResource(R.string.assistant_page_gradient_background))
                },
                description = {
                    Text(stringResource(R.string.assistant_page_gradient_background_desc))
                },
                tail = {
                    Switch(
                        contentDescription = stringResource(R.string.assistant_page_gradient_background),
                        checked = assistant.useGradientBackground,
                        onCheckedChange = {
                            onUpdate(
                                assistant.copy(
                                    useGradientBackground = it
                                )
                            )
                        }
                    )
                }
            )

            if (!assistant.useGradientBackground) {
                HorizontalDivider()

                BackgroundPicker(
                    modifier = Modifier.padding(8.dp),
                    background = assistant.background,
                    backgroundOpacity = assistant.backgroundOpacity,
                    onUpdate = { background ->
                        onUpdate(
                            assistant.copy(
                                background = background
                            )
                        )
                    }
                )
            }

            if (!assistant.useGradientBackground && assistant.background != null) {
                val backgroundOpacity = assistant.backgroundOpacity.coerceIn(0f, 1f)
                var backgroundOpacityInput by remember(backgroundOpacity) {
                    mutableStateOf(backgroundOpacity)
                }
                HorizontalDivider()
                FormItem(
                    modifier = Modifier.padding(8.dp),
                    label = {
                        Text(stringResource(R.string.assistant_page_background_opacity))
                    },
                    description = {
                        Text(stringResource(R.string.assistant_page_background_opacity_desc))
                    }
                ) {
                    Slider(
                        value = backgroundOpacityInput,
                        onValueChange = {
                            backgroundOpacityInput = it
                        },
                        onValueChangeFinished = {
                            onUpdate(
                                assistant.copy(
                                    backgroundOpacity = backgroundOpacityInput.toFixed(2).toFloatOrNull()?.coerceIn(0f, 1f) ?: 1.0f
                                )
                            )
                        },
                        valueRange = 0f..1f,
                        steps = 19,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = stringResource(
                            R.string.assistant_page_background_opacity_value,
                            (backgroundOpacityInput * 100).roundToInt()
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.75f),
                    )
                }
            }
        }
    }
}

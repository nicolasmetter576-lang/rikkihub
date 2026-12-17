package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.provider.CustomHeader
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliAgentDefaultConfig
import me.rerere.rikkihub.data.cli.CliCatalogStore
import me.rerere.rikkihub.data.cli.CliEnvOverride
import me.rerere.rikkihub.data.cli.CliHistory
import me.rerere.rikkihub.data.cli.CliPermissionMode
import me.rerere.rikkihub.data.cli.CustomCliAgentConfig
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.CompactListItem
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.utils.plus
import me.rerere.workspace.WorkspaceShellStatus
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingCliPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val workspaceRepository: WorkspaceRepository = koinInject()
    val runtimeManager: WorkspaceRuntimeManager = koinInject()
    val catalogStore: CliCatalogStore = koinInject()
    val chatService: ChatService = koinInject()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    LaunchedEffect(catalogStore) {
        catalogStore.ensureLoaded()
    }

    val sharedRuntimeSnapshot by runtimeManager.sharedRuntimeState.collectAsState()
    val allWorkspaces by workspaceRepository.listFlow().collectAsState(initial = emptyList())
    val localReadyWorkspaces = remember(allWorkspaces) {
        allWorkspaces.filter { !it.remoteEnabled && it.shellStatus == WorkspaceShellStatus.READY.name }
    }
    val catalogSnapshot by catalogStore.catalogs.collectAsState()
    val agents = remember(settings.customCliAgents, settings.builtInCliEnvOverrides) { CliAgent.all(settings) }
    val preferredHostKey = remember(settings.sharedCliWorkspaceId, sharedRuntimeSnapshot.ready, localReadyWorkspaces) {
        when (val raw = settings.sharedCliWorkspaceId) {
            null, "" -> localReadyWorkspaces.firstOrNull()?.id
            Settings.SHARED_CLI_WORKSPACE_AUTO -> if (sharedRuntimeSnapshot.ready) {
                WorkspaceRuntimeIds.SHARED_CLI_HOST_ID
            } else {
                localReadyWorkspaces.firstOrNull()?.id
            }
            else -> raw
        }
    }

    val probingAgents = remember { mutableStateMapOf<String, Boolean>() }
    val probeErrors = remember { mutableStateMapOf<String, String>() }
    var editingCustom by remember { mutableStateOf<CustomCliAgentConfig?>(null) }

    fun updateAgentDefault(agentId: String, transform: (CliAgentDefaultConfig) -> CliAgentDefaultConfig) {
        vm.updateSettings { latest ->
            latest.copy(cliAgentDefaults = upsertCliAgentDefault(latest.cliAgentDefaults, agentId, transform))
        }
    }

    Scaffold(
        topBar = {
            AppTopBar(
                title = { Text(stringResource(R.string.cli_title)) },
                navigationIcon = { BackButton() },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { innerPadding ->
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        LazyColumn(
            state = rememberSettingSearchListState(Screen.SettingCli),
            modifier = Modifier
                .fillMaxSize()
                .imePadding(),
            contentPadding = innerPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item("global_defaults") {
                val overrideCount = remember(settings.assistants) {
                    settings.assistants.count { it.defaultCliPermissionMode != null }
                }
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.cli_global_defaults_title)) },
                ) {
                    formItem(
                        headlineContent = { Text(stringResource(R.string.wc_calibrate)) },
                        supportingContent = { Text(stringResource(R.string.hub_calibration_hint)) },
                        searchKey = R.string.wc_calibrate,
                    ) {
                        var busy by remember { mutableStateOf(false) }
                        var result by remember { mutableStateOf<Int?>(null) }
                        TextButton(
                            enabled = !busy,
                            modifier = Modifier.testTag("cli_context_maintenance"),
                            onClick = {
                                busy = true
                                scope.launch {
                                    try {
                                        result = me.rerere.rikkihub.service.ContextMaintenance.refresh()
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        ) {
                            if (busy) CircularProgressIndicator(Modifier.size(18.dp))
                            else Text(stringResource(R.string.wc_calibrate))
                        }
                        result?.let { count ->
                            Text(if (count < 0) stringResource(R.string.work_error) else stringResource(R.string.wc_rebuilt, count))
                        }
                    }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.cli_default_permission_title)) },
                        supportingContent = { Text(stringResource(R.string.cli_default_permission_desc)) },
                        searchKey = R.string.cli_default_permission_title,
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CliChoiceChip(
                                label = stringResource(R.string.cli_permission_ask),
                                selected = settings.defaultCliPermissionMode == CliPermissionMode.ASK,
                                onClick = {
                                    vm.updateSettings { it.copy(defaultCliPermissionMode = CliPermissionMode.ASK) }
                                },
                                modifier = Modifier.testTag("cli_global_permission_ask"),
                            )
                            CliChoiceChip(
                                label = stringResource(R.string.cli_permission_auto),
                                selected = settings.defaultCliPermissionMode == CliPermissionMode.AUTO,
                                onClick = {
                                    vm.updateSettings { it.copy(defaultCliPermissionMode = CliPermissionMode.AUTO) }
                                },
                                modifier = Modifier.testTag("cli_global_permission_auto"),
                            )
                        }
                        if (overrideCount > 0) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = stringResource(R.string.cli_assistant_overrides_notice, overrideCount),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = {
                                        vm.updateSettings { latest ->
                                            latest.copy(
                                                assistants = latest.assistants.map { assistant ->
                                                    if (assistant.defaultCliPermissionMode != null) {
                                                        assistant.copy(defaultCliPermissionMode = null)
                                                    } else {
                                                        assistant
                                                    }
                                                },
                                            )
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.heightIn(min = 28.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.cli_assistant_overrides_reset),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }
                    }

                    formItem(
                        headlineContent = { Text(stringResource(R.string.cli_shared_env_title)) },
                        supportingContent = { Text(stringResource(R.string.cli_shared_env_desc)) },
                        searchKey = R.string.cli_shared_env_title,
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CliChoiceChip(
                                label = stringResource(R.string.cli_shared_env_off),
                                selected = settings.sharedCliWorkspaceId.isNullOrBlank(),
                                onClick = { vm.updateSettings { it.copy(sharedCliWorkspaceId = null) } },
                            )
                            CliChoiceChip(
                                label = stringResource(R.string.cli_shared_env_auto),
                                selected = settings.sharedCliWorkspaceId == Settings.SHARED_CLI_WORKSPACE_AUTO,
                                onClick = {
                                    vm.updateSettings { it.copy(sharedCliWorkspaceId = Settings.SHARED_CLI_WORKSPACE_AUTO) }
                                },
                            )
                            if (sharedRuntimeSnapshot.ready ||
                                settings.sharedCliWorkspaceId == WorkspaceRuntimeIds.SHARED_CLI_HOST_ID
                            ) {
                                CliChoiceChip(
                                    label = stringResource(R.string.workspace_shared_runtime_title),
                                    selected = settings.sharedCliWorkspaceId == WorkspaceRuntimeIds.SHARED_CLI_HOST_ID,
                                    onClick = {
                                        vm.updateSettings {
                                            it.copy(sharedCliWorkspaceId = WorkspaceRuntimeIds.SHARED_CLI_HOST_ID)
                                        }
                                    },
                                )
                            }
                            localReadyWorkspaces.forEach { ws ->
                                CliChoiceChip(
                                    label = ws.name,
                                    selected = settings.sharedCliWorkspaceId == ws.id,
                                    onClick = { vm.updateSettings { it.copy(sharedCliWorkspaceId = ws.id) } },
                                )
                            }
                        }
                    }

                    formItem(
                        headlineContent = { Text(stringResource(R.string.cli_agy_compact_title)) },
                        supportingContent = {
                            Text(stringResource(R.string.cli_agy_compact_hint, "700000 / 800K / 0.5M / 80%"))
                        },
                        searchKey = R.string.cli_agy_compact_title,
                    ) {
                        val stored = settings.builtInCliEnvOverrides.firstOrNull { it.id == CliAgent.AGY }
                            ?.envVars?.lastOrNull { it.name == CliAgent.AGY_COMPACT_OVERRIDE }?.value
                        val initial = stored?.trim()?.takeIf { CliAgent.parseAgyCompactThreshold(it) != null }.orEmpty()
                        var text by remember(stored) { mutableStateOf(initial) }
                        val value = text.trim()
                        val invalid = value.isNotEmpty() && CliAgent.parseAgyCompactThreshold(value) == null
                        fun save(threshold: String) {
                            vm.updateSettings { latest ->
                                latest.editBuiltInEnv(CliAgent.AGY) { env ->
                                    val others = env.filterNot { it.name == CliAgent.AGY_COMPACT_OVERRIDE }
                                    if (threshold.isEmpty()) others else others + CustomHeader(CliAgent.AGY_COMPACT_OVERRIDE, threshold)
                                }
                            }
                        }
                        OutlinedTextField(
                            value = text,
                            onValueChange = { text = it },
                            placeholder = {
                                Text(stringResource(if (!stored.isNullOrBlank() && initial.isEmpty()) {
                                    R.string.cli_agy_compact_existing
                                } else R.string.cli_option_follow_cli_default))
                            },
                            singleLine = true,
                            isError = invalid,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.fillMaxWidth().testTag("cli_agy_compact"),
                        )
                        if (invalid) Text(
                            text = stringResource(R.string.cli_agy_compact_invalid),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            if (stored != null || text.isNotEmpty()) {
                                TextButton(
                                    onClick = {
                                        text = ""
                                        if (stored != null) save("")
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.heightIn(min = 28.dp).testTag("cli_agy_compact_default"),
                                ) {
                                    Text(stringResource(R.string.tavern_note_use_default), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            TextButton(
                                enabled = !invalid && value != initial,
                                onClick = { save(value) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.heightIn(min = 28.dp).testTag("cli_agy_compact_save"),
                            ) {
                                Text(stringResource(R.string.chat_page_save), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }

                    switchItem(
                        checked = settings.cliHistoryPrompt.enabled,
                        onCheckedChange = { enabled ->
                            vm.updateSettings { it.copy(cliHistoryPrompt = it.cliHistoryPrompt.copy(enabled = enabled)) }
                        },
                        supportingContent = { Text(stringResource(R.string.cli_history_desc)) },
                        searchKey = R.string.cli_history_title,
                        modifier = Modifier.testTag("cli_history_enabled"),
                    ) {
                        Text(stringResource(R.string.cli_history_title))
                    }

                    if (settings.cliHistoryPrompt.enabled) {
                        formItem(
                            headlineContent = { Text(stringResource(R.string.cli_history_guide_title)) },
                            supportingContent = { Text(stringResource(R.string.cli_history_guide_desc)) },
                            searchKey = R.string.cli_history_guide_title,
                        ) {
                            val stored = settings.cliHistoryPrompt.guide
                            var text by remember(stored) { mutableStateOf(stored) }
                            OutlinedTextField(
                                value = text,
                                onValueChange = { text = it },
                                placeholder = {
                                    Text(CliHistory.GUIDE, style = MaterialTheme.typography.bodySmall)
                                },
                                textStyle = MaterialTheme.typography.bodySmall,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("cli_history_guide"),
                                minLines = 3,
                            )
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                if (stored.isNotEmpty()) {
                                    TextButton(
                                        onClick = {
                                            vm.updateSettings { it.copy(cliHistoryPrompt = it.cliHistoryPrompt.copy(guide = "")) }
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        modifier = Modifier.heightIn(min = 28.dp),
                                    ) {
                                        Text(
                                            stringResource(R.string.tavern_note_use_default),
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = {
                                        vm.updateSettings { it.copy(cliHistoryPrompt = it.cliHistoryPrompt.copy(guide = text.trim())) }
                                    },
                                    enabled = text.trim() != stored,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier
                                        .heightIn(min = 28.dp)
                                        .testTag("cli_history_guide_save"),
                                ) {
                                    Text(
                                        stringResource(R.string.chat_page_save),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item("default_options") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.cli_default_options_title)) },
                ) {
                    formItem(
                        headlineContent = { Text(stringResource(R.string.cli_default_options_title)) },
                        supportingContent = { Text(stringResource(R.string.cli_default_options_desc)) },
                        searchKey = R.string.cli_default_options_title,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            agents.forEachIndexed { index, agent ->
                                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                val catalog = catalogSnapshot.resolve(agent.id, preferredHostKey)
                                val savedDefault = settings.cliAgentDefaults.firstOrNull { it.id == agent.id }
                                val isLoading = probingAgents[agent.id] == true
                                val errorMsg = probeErrors[agent.id]

                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = agent.name,
                                                style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = agent.executable,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        TextButton(
                                            enabled = !isLoading,
                                            onClick = {
                                                scope.launch {
                                                    probingAgents[agent.id] = true
                                                    probeErrors.remove(agent.id)
                                                    try {
                                                        val runtime = chatService.probeCliCatalog(agent.id, workspaceId = null)
                                                        if (!runtime.hasCatalogChoices) {
                                                            probeErrors[agent.id] = context.getString(R.string.cli_probe_no_options)
                                                        }
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Throwable) {
                                                        probeErrors[agent.id] = e.message?.ifBlank { null } ?: e.toString()
                                                    } finally {
                                                        probingAgents.remove(agent.id)
                                                    }
                                                }
                                            },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                            modifier = Modifier
                                                .heightIn(min = 26.dp)
                                                .testTag("cli_probe_${agent.executable}"),
                                        ) {
                                            if (isLoading) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier
                                                        .size(14.dp)
                                                        .padding(end = 4.dp),
                                                    strokeWidth = 2.dp,
                                                )
                                                Text(
                                                    text = stringResource(R.string.cli_loading_options),
                                                    style = MaterialTheme.typography.labelMedium,
                                                )
                                            } else {
                                                Text(
                                                    text = stringResource(
                                                        if (catalog?.hasChoices == true) R.string.cli_refresh_options else R.string.cli_load_options,
                                                    ),
                                                    style = MaterialTheme.typography.labelMedium,
                                                )
                                            }
                                        }
                                    }

                                    if (!errorMsg.isNullOrBlank()) {
                                        Text(
                                            text = errorMsg,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    }

                                    if (catalog == null || !catalog.hasChoices) {
                                        Text(
                                            text = stringResource(R.string.cli_options_empty_cache_hint),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    } else if (catalog.configOptions.isNotEmpty()) {
                                        catalog.configOptions.forEach { option ->
                                            val chosen = savedDefault?.configValues?.get(option.id)
                                            Text(
                                                text = option.name,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                CliChoiceChip(
                                                    label = stringResource(R.string.cli_option_follow_cli_default),
                                                    selected = chosen == null,
                                                    onClick = {
                                                        updateAgentDefault(agent.id) {
                                                            it.copy(configValues = it.configValues - option.id)
                                                        }
                                                    },
                                                )
                                                option.options.forEach { choice ->
                                                    CliChoiceChip(
                                                        label = choice.name.ifBlank { choice.id },
                                                        selected = chosen == choice.id,
                                                        onClick = {
                                                            updateAgentDefault(agent.id) {
                                                                it.copy(
                                                                    configValues = it.configValues + (option.id to choice.id),
                                                                    modelId = if (option.category == "model") null else it.modelId,
                                                                    modeId = if (option.category == "mode") null else it.modeId,
                                                                )
                                                            }
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                    } else {
                                        if (catalog.models.isNotEmpty()) {
                                            val chosen = savedDefault?.modelId?.takeIf { it.isNotBlank() }
                                            Text(
                                                text = stringResource(R.string.cli_model),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                CliChoiceChip(
                                                    label = stringResource(R.string.cli_option_follow_cli_default),
                                                    selected = chosen == null,
                                                    onClick = { updateAgentDefault(agent.id) { it.copy(modelId = null) } },
                                                )
                                                catalog.models.forEach { model ->
                                                    CliChoiceChip(
                                                        label = model.name.ifBlank { model.id },
                                                        selected = chosen == model.id,
                                                        onClick = { updateAgentDefault(agent.id) { it.copy(modelId = model.id) } },
                                                    )
                                                }
                                            }
                                        }
                                        if (catalog.modes.isNotEmpty()) {
                                            val chosen = savedDefault?.modeId?.takeIf { it.isNotBlank() }
                                            Text(
                                                text = stringResource(R.string.cli_mode),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                CliChoiceChip(
                                                    label = stringResource(R.string.cli_option_follow_cli_default),
                                                    selected = chosen == null,
                                                    onClick = { updateAgentDefault(agent.id) { it.copy(modeId = null) } },
                                                )
                                                catalog.modes.forEach { mode ->
                                                    CliChoiceChip(
                                                        label = mode.name.ifBlank { mode.id },
                                                        selected = chosen == mode.id,
                                                        onClick = { updateAgentDefault(agent.id) { it.copy(modeId = mode.id) } },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item("builtin_env") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.cli_builtin)) },
                ) {
                    formItem(
                        headlineContent = { Text(stringResource(R.string.cli_builtin)) },
                        supportingContent = { Text(stringResource(R.string.cli_env_hint)) },
                        searchKey = R.string.cli_builtin,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            CliAgent.BUILT_IN.forEach { agent ->
                                val stored = settings.builtInCliEnvOverrides.firstOrNull { it.id == agent.id }?.envVars.orEmpty()
                                val editable = if (agent.id == CliAgent.AGY) {
                                    stored.filterNot { it.name == CliAgent.AGY_COMPACT_OVERRIDE }
                                } else stored
                                var text by remember(agent.id, editable) { mutableStateOf(cliEnvText(editable)) }
                                OutlinedTextField(
                                    value = text,
                                    onValueChange = { text = it },
                                    label = { Text("${agent.name} · ${stringResource(R.string.cli_field_env)}") },
                                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("cli_env_${agent.executable}"),
                                    minLines = 2,
                                )
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                    TextButton(
                                        onClick = {
                                            val vars = parseCliEnv(text)
                                            vm.updateSettings { current ->
                                                current.editBuiltInEnv(agent.id) { latest ->
                                                    if (agent.id == CliAgent.AGY && vars.none { it.name == CliAgent.AGY_COMPACT_OVERRIDE }) {
                                                        vars + latest.filter { it.name == CliAgent.AGY_COMPACT_OVERRIDE }
                                                    } else vars
                                                }
                                            }
                                            if (agent.id == CliAgent.AGY && vars.any { it.name == CliAgent.AGY_COMPACT_OVERRIDE }) {
                                                text = cliEnvText(vars.filterNot { it.name == CliAgent.AGY_COMPACT_OVERRIDE })
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        modifier = Modifier
                                            .heightIn(min = 28.dp)
                                            .testTag("cli_env_save_${agent.executable}"),
                                    ) {
                                        Text(
                                            stringResource(R.string.chat_page_save),
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item("custom_agents") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.cli_custom)) },
                ) {
                    formItem(
                        headlineContent = { Text(stringResource(R.string.cli_custom)) },
                        supportingContent = { Text(stringResource(R.string.cli_custom_note)) },
                        searchKey = R.string.cli_custom,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            settings.customCliAgents.forEach { config ->
                                CompactListItem(
                                    headlineContent = { Text(config.name.ifBlank { config.executable }) },
                                    supportingContent = { Text((listOf(config.executable) + config.args).joinToString(" ")) },
                                    trailingContent = {
                                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                            TextButton(
                                                onClick = { editingCustom = config },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                                modifier = Modifier.heightIn(min = 28.dp),
                                            ) {
                                                Text(stringResource(R.string.edit), style = MaterialTheme.typography.labelMedium)
                                            }
                                            TextButton(
                                                onClick = {
                                                    vm.updateSettings { current ->
                                                        current.copy(
                                                            customCliAgents = current.customCliAgents.filter { it.id != config.id },
                                                            cliAgentDefaults = current.cliAgentDefaults.filter { it.id != config.id },
                                                        )
                                                    }
                                                },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                                modifier = Modifier.heightIn(min = 28.dp),
                                            ) {
                                                Text(stringResource(R.string.delete), style = MaterialTheme.typography.labelMedium)
                                            }
                                        }
                                    },
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                )
                            }
                            TextButton(
                                onClick = { editingCustom = CustomCliAgentConfig() },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.heightIn(min = 28.dp),
                            ) {
                                Text(stringResource(R.string.cli_add_custom), style = MaterialTheme.typography.labelMedium)
                            }
                            editingCustom?.let { config ->
                                CustomCliAgentEditor(
                                    config = config,
                                    onCancel = { editingCustom = null },
                                    onSave = { saved ->
                                        vm.updateSettings { current ->
                                            val exists = current.customCliAgents.any { it.id == saved.id }
                                            current.copy(
                                                customCliAgents = if (exists) {
                                                    current.customCliAgents.map { if (it.id == saved.id) saved else it }
                                                } else {
                                                    current.customCliAgents + saved
                                                },
                                            )
                                        }
                                        editingCustom = null
                                    },
                                )
                            }
                        }
                    }
                }
            }

            item("bottom_spacer") {
                Spacer(Modifier.size(8.dp))
            }
        }
        }
    }
}

internal fun upsertCliAgentDefault(
    current: List<CliAgentDefaultConfig>,
    agentId: String,
    transform: (CliAgentDefaultConfig) -> CliAgentDefaultConfig,
): List<CliAgentDefaultConfig> {
    val existing = current.firstOrNull { it.id == agentId } ?: CliAgentDefaultConfig(id = agentId)
    val updated = transform(existing)
    val others = current.filterNot { it.id == agentId }
    return if (updated.isEmpty) others else others + updated
}

private fun Settings.editBuiltInEnv(agentId: String, edit: (List<CustomHeader>) -> List<CustomHeader>): Settings {
    val vars = edit(builtInCliEnvOverrides.firstOrNull { it.id == agentId }?.envVars.orEmpty())
    return copy(
        builtInCliEnvOverrides = builtInCliEnvOverrides.filterNot { it.id == agentId } +
            listOfNotNull(CliEnvOverride(agentId, vars).takeIf { vars.isNotEmpty() }),
    )
}

private fun cliEnvText(vars: List<CustomHeader>): String = vars.joinToString("\n") { "${it.name}=${it.value}" }

private fun parseCliEnv(text: String): List<CustomHeader> = text.lines().mapNotNull { line ->
    val index = line.indexOf('=')
    if (index <= 0) return@mapNotNull null
    CustomHeader(line.substring(0, index).trim(), line.substring(index + 1))
}.filter { CliAgent.isAllowedEnvName(it.name) }

@Composable
private fun CustomCliAgentEditor(
    config: CustomCliAgentConfig,
    onCancel: () -> Unit,
    onSave: (CustomCliAgentConfig) -> Unit,
) {
    var name by remember(config.id) { mutableStateOf(config.name) }
    var executable by remember(config.id) { mutableStateOf(config.executable) }
    var args by remember(config.id) { mutableStateOf(config.args.joinToString(" ")) }
    var env by remember(config.id) { mutableStateOf(cliEnvText(config.envVars)) }
    var login by remember(config.id) { mutableStateOf(config.loginCommand) }
    var install by remember(config.id) { mutableStateOf(config.installCommand) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.cli_field_name)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(executable, { executable = it }, label = { Text(stringResource(R.string.cli_field_executable)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(args, { args = it }, label = { Text(stringResource(R.string.cli_field_args)) }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            env,
            { env = it },
            label = { Text(stringResource(R.string.cli_field_env)) },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
        )
        OutlinedTextField(login, { login = it }, label = { Text(stringResource(R.string.cli_field_login)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(install, { install = it }, label = { Text(stringResource(R.string.cli_field_install)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)) {
            TextButton(
                onClick = onCancel,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.heightIn(min = 28.dp),
            ) { Text(stringResource(R.string.cancel), style = MaterialTheme.typography.labelMedium) }
            TextButton(
                enabled = executable.isNotBlank(),
                onClick = {
                    onSave(
                        config.copy(
                            name = name.trim(),
                            executable = executable.trim(),
                            args = args.split(Regex("\\s+")).filter { it.isNotBlank() },
                            envVars = parseCliEnv(env),
                            loginCommand = login.trim(),
                            installCommand = install.trim(),
                        ),
                    )
                },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.heightIn(min = 28.dp),
            ) { Text(stringResource(R.string.chat_page_save), style = MaterialTheme.typography.labelMedium) }
        }
    }
}

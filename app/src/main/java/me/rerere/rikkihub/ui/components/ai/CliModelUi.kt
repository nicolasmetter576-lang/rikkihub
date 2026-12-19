package me.rerere.rikkihub.ui.components.ai

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.provider.CliModelInfo
import me.rerere.ai.provider.CliVision
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.ProviderSetting.AntigravityCli
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.cli.*
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.data.workspace.WorkspaceEnvMirror
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceTerminalPage
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceVM
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

internal fun List<ProviderSetting>.cliFor(id: Uuid?): AntigravityCli? =
    firstOrNull { it is AntigravityCli && it.models.any { model -> model.id == id } } as? AntigravityCli

internal fun AntigravityCli.issue(id: String, effort: String?): Int? {
    val reason = unavailableReason(id, effort) ?: return null
    return when {
        needsBinding || hostId == null -> R.string.agy_bind
        refreshError != null -> when {
            "登录" in reason -> R.string.agy_sign_in
            "安装" in reason -> R.string.agy_install
            else -> R.string.agy_check
        }
        catalog[id]?.unavailableReason != null -> R.string.agy_removed
        resetUnavailableEffort(id, effort) != effort -> R.string.agy_effort_removed
        else -> R.string.agy_check
    }
}

internal fun CliModelInfo.visionLabel() = when (vision) {
    CliVision.UNKNOWN -> R.string.agy_unknown
    CliVision.UNSUPPORTED -> R.string.agy_text
    CliVision.SUPPORTED -> R.string.agy_vision
}

@Composable
internal fun Model.selectionLabel(providers: List<ProviderSetting>, effort: String?): String {
    val name = displayName.ifBlank { modelId }
    val provider = providers.cliFor(id) ?: return name
    val info = provider.catalog[modelId]
    val suffix = provider.issue(modelId, effort)?.let { stringResource(it) }
        ?: info?.efforts?.firstOrNull { it.id == effort }?.label
    return if (suffix == null) name else "$name · $suffix"
}

@Composable
internal fun CliEfforts(info: CliModelInfo?, current: String?, selected: Boolean = true, onSelect: (String?) -> Unit) {
    if (info == null || info.efforts.isEmpty()) return
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        CliChoiceChip(stringResource(R.string.setting_display_page_chat_font_family_default),
            selected && current == null, { onSelect(null) })
        info.efforts.forEach { option ->
            CliChoiceChip(option.label, selected && option.id == current, { onSelect(option.id) })
        }
    }
}

@Composable
internal fun CliParameters(provider: AntigravityCli, modelId: Uuid?, effort: String?, onChange: (String?) -> Unit) {
    val model = provider.models.first { it.id == modelId }
    val info = provider.catalog[model.modelId]
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (!info?.efforts.isNullOrEmpty()) {
            Text(stringResource(R.string.agy_effort), style = MaterialTheme.typography.labelMedium)
            CliEfforts(info, effort, onSelect = onChange)
        }
        Text(stringResource(R.string.agy_parameters), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun cliRuntime() = (koinInject<ProviderManager>().getProvider("antigravity_cli") as AntigravityCliProvider).runtime

internal class CliCatalogControls(
    val hosts: List<CliHost>,
    val current: CliHost?,
    val refreshing: Boolean,
    val configure: () -> Unit,
    val refresh: (String?) -> Unit,
)

@Composable
internal fun cliCatalogControls(settings: Settings, provider: AntigravityCli): CliCatalogControls {
    val runtime = cliRuntime()
    val scope = koinInject<AppScope>()
    val busy by runtime.refreshing.collectAsStateWithLifecycle()
    val toaster = LocalToaster.current
    val failed = stringResource(R.string.agy_check)
    var hosts by remember { mutableStateOf(emptyList<CliHost>()) }
    var setup by remember { mutableStateOf<CliHost?>(null) }
    // Finish publishing the probe even if the picker is closed while the CLI starts.
    fun probe(hostId: String?, automatic: Boolean = false) {
        scope.launch {
            try {
                if (automatic) runtime.ensureCatalogIfNeeded() else runtime.refresh(hostId)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (!automatic) toaster.show(failed)
            }
        }
    }
    LaunchedEffect(runtime, busy, provider.sourceRevision) { hosts = runtime.hosts() }
    LaunchedEffect(runtime) {
        if (provider.enabled && (provider.models.isEmpty() || provider.needsBinding) && provider.refreshError == null) {
            probe(null, automatic = true)
        }
    }
    val current = hosts.find { it.id == provider.hostId }
        ?: hosts.find { it.ready && it.installed } ?: hosts.find { it.ready } ?: hosts.firstOrNull()
    setup?.let { host ->
        if (!host.ready) {
            val vm: WorkspaceVM = koinViewModel()
            val shared by vm.sharedRuntime.collectAsStateWithLifecycle()
            val progress by vm.sharedInstallProgress.collectAsStateWithLifecycle()
            val error by vm.sharedInstallError.collectAsStateWithLifecycle()
            var started by remember { mutableStateOf(false) }
            var mirror by remember { mutableStateOf(vm.lastEnvMirror) }
            ModalBottomSheet(onDismissRequest = { setup = null }) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.workspace_shared_runtime_title), style = MaterialTheme.typography.titleMedium)
                    if (started || progress != null) {
                        Text(error ?: stringResource(R.string.agy_setting_up), style = MaterialTheme.typography.bodySmall)
                    }
                    if (progress == null && (!started || error != null)) {
                        Text(stringResource(R.string.workspace_shared_mirror_label), style = MaterialTheme.typography.labelMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            CliChoiceChip(stringResource(R.string.workspace_shared_mirror_china), mirror == WorkspaceEnvMirror.CHINA,
                                { mirror = WorkspaceEnvMirror.CHINA })
                            CliChoiceChip(stringResource(R.string.workspace_shared_mirror_official), mirror == WorkspaceEnvMirror.OFFICIAL,
                                { mirror = WorkspaceEnvMirror.OFFICIAL })
                            CliChoiceChip(stringResource(R.string.common_install), false, {
                                started = true
                                vm.installShared(mirror)
                            })
                        }
                    }
                }
            }
            LaunchedEffect(shared.ready) {
                if (shared.ready) {
                    hosts = runtime.hosts()
                    setup = hosts.firstOrNull { it.isShared && it.ready }
                }
            }
        } else {
            val agent = CliAgent.find(settings, CliAgent.AGY)!!
            val finish = {
                setup = null
                probe(host.id)
            }
            ModalBottomSheet(onDismissRequest = finish) {
                Box(Modifier.fillMaxWidth().fillMaxHeight(0.76f)) {
                    WorkspaceTerminalPage(host.id, if (host.installed) agent.loginCommand else agent.installCommand, finish)
                }
            }
        }
    }
    return CliCatalogControls(hosts, current, busy, { setup = current ?: hosts.firstOrNull() }, { probe(it) })
}

@Composable
internal fun CliHostPicker(controls: CliCatalogControls, inline: Boolean = false) {
    var choosing by remember { mutableStateOf(false) }
    val hosts = controls.hosts.filter { it.ready || it.isShared }
    val current = controls.current
    @Composable fun label(host: CliHost?) = if (host == null || host.isShared) stringResource(R.string.agy_shared) else host.name
    if (inline) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            hosts.forEach { host ->
                CliChoiceChip(label(host), host == current, { controls.refresh(host.id) },
                    enabled = !controls.refreshing && host.ready)
            }
        }
    } else {
        Box {
            val multiple = hosts.count { it.ready } > 1
            CliChoiceChip(label(current) + if (multiple) " ▾" else "", false,
                { if (multiple) choosing = true else if (current?.ready == true) controls.refresh(current.id) else controls.configure() },
                enabled = !controls.refreshing)
            DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
                hosts.filter { it.ready }.forEach { host ->
                    DropdownMenuItem(text = { Text(label(host)) }, onClick = {
                        choosing = false
                        controls.refresh(host.id)
                    })
                }
            }
        }
    }
}

@Composable
internal fun CliCatalogStatus(provider: AntigravityCli, controls: CliCatalogControls) {
    if (provider.models.isNotEmpty() && provider.refreshError == null && !provider.needsBinding && !controls.refreshing) return
    val host = controls.current
    val missing = host?.installed == false || host?.ready == false
    val binding = (provider.needsBinding || provider.hostId != host?.id) && !missing
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(when {
            controls.refreshing || host == null -> R.string.agy_loading
            !host.ready -> R.string.agy_no_environment
            missing -> R.string.agy_install
            binding -> R.string.agy_bind
            provider.refreshError != null -> provider.issue("", null) ?: R.string.agy_check
            else -> R.string.agy_check
        }), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        if (!controls.refreshing && host != null) {
            CliChoiceChip(stringResource(when {
                missing -> R.string.cli_install
                binding -> R.string.agy_bind_action
                else -> R.string.agy_configure
            }), false, { if (binding) controls.refresh(host.id) else controls.configure() })
            if (!missing && !binding) {
                CliChoiceChip(stringResource(R.string.cli_agy_refresh), false, { controls.refresh(provider.hostId) })
            }
        }
    }
}

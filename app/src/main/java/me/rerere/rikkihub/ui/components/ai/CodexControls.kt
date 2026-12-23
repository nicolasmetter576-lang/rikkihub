package me.rerere.rikkihub.ui.components.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.codex.CodexAccountRepository
import me.rerere.rikkihub.data.codex.CodexDialog
import me.rerere.rikkihub.data.codex.CodexProvider
import me.rerere.rikkihub.data.codex.CodexSessions
import me.rerere.rikkihub.data.codex.displayIdentity
import me.rerere.rikkihub.data.codex.isAvailable
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable
internal fun CodexAvailability(model: String) {
    val accounts by koinInject<CodexAccountRepository>().accounts.collectAsStateWithLifecycle()
    val enabled = accounts.filter { it.enabled }
    val supported = enabled.count { account ->
        account.isAvailable() && model !in account.deniedModels && account.models.any { it.slug == model }
    }
    Text(stringResource(R.string.codex_available, supported, enabled.size),
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun CodexConnectionSettings(repository: CodexAccountRepository) {
    val options by repository.preferences.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    Text("${stringResource(R.string.codex_connection)} · Codex ${CodexProvider.CLIENT_VERSION} · ${CodexProvider.CHECKED_ON}",
        style = MaterialTheme.typography.labelMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("auto" to R.string.codex_mode_auto, "http" to R.string.codex_mode_http,
            "websocket" to R.string.codex_mode_ws).forEach { (name, label) ->
            FilterChip(selected = options.transport == name,
                onClick = { scope.launch { repository.configure { it.copy(transport = name) } } },
                label = { Text(stringResource(label)) })
        }
    }
}

@Composable
internal fun CodexModelControls(id: Uuid, model: Model, setting: ProviderSetting.Codex, dialog: CodexDialog) {
    val repository = koinInject<CodexAccountRepository>()
    val sessions = koinInject<CodexSessions>()
    val provider = koinInject<ProviderManager>()
    val scope = rememberCoroutineScope()
    val state by repository.preferences.collectAsStateWithLifecycle()
    val accounts = state.accounts.filter { it.enabled }
    val usable = accounts.filter { it.isAvailable() && model.modelId !in it.deniedModels &&
        it.models.any { cap -> cap.slug == model.modelId } }
    val selected = usable.filter { dialog.account == null || it.key == dialog.account }
    val capabilities = selected.mapNotNull { account -> account.models.find { it.slug == model.modelId } }
    val windows = capabilities.mapNotNull { it.context }
    val maximums = capabilities.mapNotNull { it.maxContext }
    val fast = model.id.toString() in dialog.fast
    val supportsFast = selected.any { account -> account.models.any { it.slug == model.modelId && it.fast } }
    var confirmFast by remember { mutableStateOf(false) }
    var batch by remember { mutableStateOf(false) }
    val missing = dialog.account != null && state.accounts.none { it.key == dialog.account }
    fun change(action: String, key: String? = null) {
        scope.launch { sessions.change(id.toString(), action, key, model.id.toString(), repository) }
    }

    LaunchedEffect(setting.id) {
        (provider.getProvider("codex") as CodexProvider).refreshCatalog(setting)
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        fun range(values: List<Int>) = listOfNotNull(values.minOrNull(), values.maxOrNull()).distinct().joinToString("–")
        Text(listOfNotNull(stringResource(R.string.codex_available, usable.size, accounts.size),
            windows.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.codex_default_window, range(it)) },
            maximums.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.codex_max_window, range(it)) })
            .filter(String::isNotBlank).joinToString(" · "), style = MaterialTheme.typography.labelMedium)
        if (missing) {
            Text(stringResource(R.string.codex_relink), color = MaterialTheme.colorScheme.error)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(batch, { batch = it })
                Text(stringResource(R.string.codex_rebind), style = MaterialTheme.typography.bodySmall)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(dialog.account == null, { change(if (batch && missing) "rebind" else "account") },
                label = { Text(stringResource(R.string.codex_auto)) })
            FilterChip(fast, { if (!fast && !state.fastInformed) confirmFast = true else change("fast") },
                enabled = supportsFast || fast, label = { Text("Fast") })
            accounts.forEach { account ->
                FilterChip(dialog.account == account.key, {
                    change(if (batch && missing) "rebind" else "account", account.key)
                }, label = {
                    Text(account.displayIdentity() + if (account.catalogFailed || account !in usable)
                        " · " + stringResource(R.string.codex_pending) else "", maxLines = 1)
                })
            }
        }
    }
    if (confirmFast) AlertDialog(
        onDismissRequest = { confirmFast = false },
        text = { Text(stringResource(R.string.codex_fast_hint)) },
        confirmButton = { TextButton(onClick = { confirmFast = false; change("fast") }) { Text(stringResource(R.string.confirm)) } },
        dismissButton = { TextButton(onClick = { confirmFast = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
internal fun CodexNotices(id: Uuid, dialog: CodexDialog, openModels: () -> Unit) {
    val repository = koinInject<CodexAccountRepository>()
    val sessions = koinInject<CodexSessions>()
    val chat = koinInject<ChatService>()
    val scope = rememberCoroutineScope()
    val state by repository.preferences.collectAsStateWithLifecycle()
    val accounts = state.accounts.filter { it.enabled }
    val issue = dialog.conflict
    var expanded by remember(id, issue, dialog.trial) { mutableStateOf(issue != null) }
    var key by remember(id, issue) { mutableStateOf<String?>(null) }
    var once by remember(id, issue) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    if (accounts.size > 1 && !state.informed && dialog.account == null) {
        AlertDialog(onDismissRequest = {}, text = { Text(stringResource(R.string.codex_share_history)) },
            confirmButton = {
                TextButton(onClick = { scope.launch { repository.configure { it.copy(informed = true) } } }) {
                    Text(stringResource(R.string.confirm))
                }
            })
        return
    }
    if (issue == null) return
    val trial = issue == "trial"
    fun resume(normal: Boolean) {
        busy = true
        scope.launch {
            try {
                if (trial) sessions.change(id.toString(), "trial", null, null, repository)
                chat.resumeCodex(id, key, once, normal)
                expanded = false
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            } finally { busy = false }
        }
    }
    TextButton(onClick = { expanded = true }) {
        Text(stringResource(if (trial) R.string.codex_pending else R.string.codex_conflict))
    }
    if (expanded) AlertDialog(
        onDismissRequest = { expanded = false },
        title = { Text(stringResource(if (trial) R.string.codex_pending else R.string.codex_conflict)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (trial) {
                    Text(stringResource(R.string.codex_trial))
                    accounts.find { dialog.trial?.startsWith(it.key + "/") == true }?.let { Text(it.displayIdentity()) }
                } else {
                    Text(if (issue == "interrupted") stringResource(R.string.codex_retry_warning) else issue)
                    if (dialog.turn?.paused == true) {
                        Text(stringResource(R.string.codex_history), style = MaterialTheme.typography.bodySmall)
                        val running by sessions.running.collectAsStateWithLifecycle()
                        running.keys.filter { it.owner == id.toString() }.forEach { task ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val label = accounts.find { it.key == task.account }?.displayIdentity().orEmpty()
                                Text("${task.model} · $label", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                TextButton(onClick = { sessions.stop(task.owner, task.id) }) {
                                    Text(stringResource(R.string.stop))
                                }
                            }
                        }
                        accounts.filter { it.isAvailable() }.forEach { account ->
                            FilterChip(account.key == (key ?: dialog.turn.key), { key = account.key },
                                label = { Text(account.displayIdentity()) })
                        }
                        if (key != null) Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(once, { once = it })
                            Text(stringResource(R.string.codex_once))
                        }
                    } else {
                        TextButton(onClick = { expanded = false; openModels() }) {
                            Text(stringResource(R.string.codex_pinned))
                        }
                    }
                    if ("Fast" in issue) TextButton(enabled = !busy, onClick = { resume(true) }) {
                        Text(stringResource(R.string.codex_ordinary))
                    }
                }
                if (failed) Text(stringResource(R.string.codex_refresh_failed), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = { resume(false) }) {
                Text(stringResource(if (trial) R.string.confirm else R.string.codex_resume))
            }
        },
        dismissButton = { TextButton(onClick = { expanded = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

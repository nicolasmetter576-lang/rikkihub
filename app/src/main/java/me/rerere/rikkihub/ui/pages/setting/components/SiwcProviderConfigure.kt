package me.rerere.rikkihub.ui.pages.setting.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.Switch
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.DEFAULT_SIWC_PROVIDER_ID
import me.rerere.rikkihub.data.siwc.SIWC_USAGE
import me.rerere.rikkihub.data.siwc.SiwcAccount
import me.rerere.rikkihub.data.siwc.SiwcAccounts
import me.rerere.rikkihub.data.siwc.SiwcFailure
import org.koin.compose.koinInject

@Composable
internal fun SiwcUsageLink() {
    val browser = LocalUriHandler.current
    TextButton(onClick = { browser.openUri(SIWC_USAGE) }) {
        Text(stringResource(R.string.siwc_manage))
    }
}

@Composable
internal fun SiwcUsageNotice(enabled: Boolean) {
    val accounts = koinInject<SiwcAccounts>()
    val state by accounts.state.collectAsStateWithLifecycle()
    LaunchedEffect(accounts) { runCatching { accounts.load() } }
    val selected = state?.selected
    val label = when {
        !enabled -> R.string.siwc_personal_chat
        selected?.tokens == null -> R.string.siwc_signed_out
        !selected.tokens.granted -> R.string.siwc_identity
        selected.limited -> R.string.siwc_limited
        selected.catalog.isEmpty() -> R.string.siwc_models
        else -> R.string.siwc_plan
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
        SiwcUsageLink()
    }
}

@Composable
internal fun SiwcProviderConfigure(
    provider: ProviderSetting.Siwc,
    onEnable: (Boolean) -> Unit,
    showModels: Boolean,
) {
    if (provider.id != DEFAULT_SIWC_PROVIDER_ID) return
    val accounts = koinInject<SiwcAccounts>()
    val state by accounts.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val browser = LocalUriHandler.current
    var task by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var waiting by remember { mutableStateOf(false) }
    var switching by remember { mutableStateOf<String?>(null) }

    fun runAction(action: suspend () -> Unit) {
        if (task != null) return
        error = null
        task = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                error = when ((e as? SiwcFailure)?.code) {
                    "authorization_declined" -> context.getString(R.string.siwc_declined)
                    "callback_timeout", "invalid_grant" -> context.getString(R.string.siwc_again)
                    "no_models" -> context.getString(R.string.siwc_empty)
                    "sign_in_required" -> context.getString(R.string.siwc_signed_out)
                    else -> listOfNotNull(context.getString(R.string.siwc_failed), (e as? SiwcFailure)?.message)
                        .joinToString(" · ")
                }
            } finally {
                waiting = false
                task = null
            }
        }
        task?.start()
    }

    LaunchedEffect(accounts) { runAction { accounts.load() } }
    val selected = state?.selected
    val granted = selected?.tokens?.granted == true
    val ready = task == null && state != null

    fun login(account: SiwcAccount?) = runAction {
        waiting = true
        accounts.signIn(context, account)
        waiting = false
        if (accounts.state.value?.selected?.tokens?.granted == true) accounts.refreshCatalog()
    }

    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showModels) {
            Text(stringResource(when {
                selected?.tokens == null -> R.string.siwc_signed_out
                !granted -> R.string.siwc_identity
                else -> R.string.siwc_plan
            }))
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.setting_provider_page_enable), Modifier.weight(1f))
                Switch(checked = provider.enabled, onCheckedChange = onEnable)
            }
            Text(stringResource(R.string.siwc_notice), style = MaterialTheme.typography.bodySmall)
            Row {
                TextButton(onClick = { browser.openUri("https://openai.com/policies/sign-in-with-chatgpt-terms/") }) {
                    Text(stringResource(R.string.siwc_terms))
                }
                SiwcUsageLink()
            }
        }
        if (task != null) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (waiting) {
            Text(stringResource(R.string.siwc_pending))
            TextButton(onClick = { task?.cancel() }) { Text(stringResource(R.string.cancel)) }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (granted) {
            if (selected.limited) Text(stringResource(R.string.siwc_limited), color = MaterialTheme.colorScheme.error)
            TextButton(enabled = ready, onClick = { runAction { accounts.refreshCatalog() } }) {
                Text(stringResource(if (selected.limited) R.string.siwc_resume else R.string.siwc_models))
            }
        }
        if (showModels) {
            provider.models.filter { it.modelId in selected?.catalog.orEmpty() && granted }.forEach { model ->
                HorizontalDivider()
                Text(model.displayName)
                if (model.modelId != model.displayName) Text(model.modelId, style = MaterialTheme.typography.bodySmall)
            }
            return@Column
        }
        state?.accounts?.forEachIndexed { index, account ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(10.dp)) {
                    if (account.revocationUnconfirmed) {
                        Text(stringResource(R.string.siwc_revoke), color = MaterialTheme.colorScheme.error)
                    }
                    val current = selected?.clientId == account.clientId
                    val prefix = if (current) stringResource(R.string.siwc_active) + " · " else ""
                    Text("$prefix#${index + 1}  ${account.email ?: "ChatGPT"}")
                    Text(stringResource(when {
                        account.tokens == null -> R.string.siwc_signed_out
                        !account.tokens.granted -> R.string.siwc_identity
                        else -> R.string.siwc_plan
                    }), style = MaterialTheme.typography.bodySmall)
                    FlowRow {
                        if (!current && account.tokens != null) {
                            TextButton(enabled = ready, onClick = { switching = account.clientId }) {
                                Text(stringResource(R.string.siwc_select))
                            }
                        }
                        TextButton(enabled = ready, onClick = { login(account) }) {
                            Text(stringResource(if (account.tokens?.granted == false) R.string.siwc_grant else R.string.siwc_again))
                        }
                        if (account.tokens != null) {
                            TextButton(enabled = ready, onClick = {
                                runAction {
                                    accounts.signOut(account.clientId)
                                }
                            }) { Text(stringResource(R.string.siwc_sign_out)) }
                        }
                    }
                }
            }
        }
        Button(enabled = ready, onClick = { login(null) }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.siwc_signin))
        }
    }
    switching?.let { id ->
        AlertDialog(
            onDismissRequest = { switching = null },
            text = { Text(stringResource(R.string.siwc_switch_note)) },
            confirmButton = {
                TextButton(onClick = {
                    switching = null
                    runAction {
                        accounts.select(id)
                        if (accounts.state.value?.selected?.tokens?.granted == true) accounts.refreshCatalog()
                    }
                }) { Text(stringResource(R.string.siwc_select)) }
            },
            dismissButton = { TextButton(onClick = { switching = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (!showModels && granted && !selected.welcomed && task == null) {
        val acknowledge = { runAction { accounts.acknowledge() } }
        AlertDialog(
            onDismissRequest = acknowledge,
            title = { Text(stringResource(R.string.siwc_plan)) },
            text = { Text(stringResource(R.string.siwc_welcome)) },
            confirmButton = { TextButton(onClick = acknowledge) { Text(stringResource(R.string.confirm)) } },
            dismissButton = { SiwcUsageLink() },
        )
    }
}

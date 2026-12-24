package me.rerere.rikkihub.ui.pages.setting.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalUriHandler
import me.rerere.rikkihub.data.codex.displayIdentity
import me.rerere.rikkihub.data.codex.isKnownFreePlan
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import androidx.compose.material3.CardDefaults
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import kotlinx.coroutines.launch
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.ui.pages.assistant.detail.CustomHeaders
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.codex.CodexAccount
import me.rerere.rikkihub.data.codex.CodexAccountRepository
import me.rerere.rikkihub.data.codex.CodexOAuthManager
import me.rerere.rikkihub.data.codex.CodexTokenStatus
import me.rerere.rikkihub.data.codex.CodexUsageWindow
import me.rerere.rikkihub.ui.context.LocalToaster
import org.koin.compose.koinInject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import me.rerere.rikkihub.ui.theme.AppSpacing

@Composable
fun CodexProviderConfigure(
    provider: ProviderSetting.Codex,
    onEdit: (ProviderSetting.Codex) -> Unit,
) {
    val repository = koinInject<CodexAccountRepository>()
    val oauthManager = koinInject<CodexOAuthManager>()
    val accounts by repository.accounts.collectAsStateWithLifecycle()
    val oauthStatus by oauthManager.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val canEnable = accounts.any { it.enabled && it.tokenStatus != CodexTokenStatus.INVALID }

    val uriHandler = LocalUriHandler.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(AppSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !oauthStatus.busy, onClick = { oauthManager.startLogin() }) {
                Text(stringResource(R.string.codex_browser))
            }
            OutlinedButton(enabled = !oauthStatus.busy, onClick = { oauthManager.startLogin(device = true) }) {
                Text(stringResource(R.string.codex_device))
            }
        }
        if (oauthStatus.phase != "idle") {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(AppSpacing.sm)) {
                    oauthStatus.target?.let { target ->
                        accounts.find { it.key == target }?.let { Text(it.displayIdentity()) }
                    }
                    Text(stringResource(when (oauthStatus.phase) {
                        "device" -> R.string.codex_device_hint
                        "phone", "waiting", "saving" -> R.string.codex_waiting
                        "confirm" -> R.string.codex_different
                        "success" -> R.string.codex_oauth_success
                        "partial" -> R.string.codex_partial
                        "expired" -> R.string.codex_expired_login
                        "ports" -> R.string.codex_oauth_ports_unavailable
                        else -> R.string.codex_failed_login
                    }))
                    oauthStatus.identity?.let { Text(it) }
                    oauthStatus.userCode?.let { code ->
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            Text(code, style = MaterialTheme.typography.headlineSmall)
                        }
                    }
                    FlowRow {
                        if (oauthStatus.phase == "device") {
                            TextButton(onClick = { uriHandler.openUri(CodexOAuthManager.DEVICE_URL) }) {
                                Text(stringResource(R.string.codex_open))
                            }
                        }
                        if (oauthStatus.phase == "phone" || oauthStatus.phase == "confirm") {
                            TextButton(onClick = { oauthManager.confirm(oauthStatus.attempt) }) {
                                Text(stringResource(if (oauthStatus.phase == "phone") R.string.codex_phone else R.string.confirm))
                            }
                        }
                        if (oauthStatus.phase != "saving") {
                            TextButton(onClick = { oauthManager.cancel(oauthStatus.attempt) }) {
                                Text(stringResource(if (oauthStatus.busy) R.string.cancel else R.string.confirm))
                            }
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.codex_enable),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = if (canEnable) {
                        stringResource(R.string.codex_round_robin_description)
                    } else {
                        stringResource(R.string.codex_sign_in_required)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = provider.enabled,
                onCheckedChange = { onEdit(provider.copy(enabled = it)) },
                enabled = provider.enabled || canEnable,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.codex_accounts_count, accounts.size),
                style = MaterialTheme.typography.titleMedium,
            )
            OutlinedButton(
                onClick = {
                    scope.launch {
                        val failed = repository.refreshAll()
                        if (failed > 0) toaster.show(
                            context.getString(R.string.codex_refresh_failed) + " ($failed)", type = ToastType.Error,
                        )
                    }
                },
                enabled = accounts.isNotEmpty(),
                shape = MaterialTheme.shapes.medium,
            ) {
                Text(stringResource(R.string.codex_check_status))
            }
        }

        if (accounts.isEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            ) {
                Text(
                    text = stringResource(R.string.codex_no_accounts),
                    modifier = Modifier.padding(AppSpacing.sm),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            accounts.forEach { account ->
                key(account.id) {
                    CodexAccountCard(
                        account = account,
                        onEnabledChange = { enabled ->
                            scope.launch { repository.setEnabled(account.id, enabled) }
                        },
                        onRefresh = {
                            scope.launch {
                                runCatching { repository.refreshAccount(account.id) }
                                    .onFailure {
                                        toaster.show(
                                            it.message ?: context.getString(
                                                R.string.codex_refresh_failed
                                            ),
                                            type = ToastType.Error,
                                        )
                                    }
                            }
                        },
                        onReauthenticate = { oauthManager.startLogin(account.key) },
                        onDevice = { oauthManager.startLogin(account.key, device = true) },
                        onDelete = {
                            scope.launch {
                                repository.delete(account.id)
                                if (repository.accounts.value.isEmpty() && provider.enabled) {
                                    onEdit(provider.copy(enabled = false))
                                }
                            }
                        },
                    )
                }
            }
        }
        me.rerere.rikkihub.ui.components.ai.CodexConnectionSettings(repository)
        CustomHeaders(provider.customHeaders) { onEdit(provider.copy(customHeaders = it)) }
    }
}

@Composable
private fun CodexAccountCard(
    account: CodexAccount,
    onEnabledChange: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onReauthenticate: () -> Unit,
    onDevice: () -> Unit,
    onDelete: () -> Unit,
) {
    var showDeleteConfirmation by remember { mutableStateOf(false) }

    if (showDeleteConfirmation) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirmation = false },
            title = { Text(stringResource(R.string.codex_remove_account_title)) },
            text = { Text(stringResource(R.string.codex_remove_account_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirmation = false
                        onDelete()
                    }
                ) {
                    Text(
                        stringResource(R.string.codex_remove),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirmation = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(
            modifier = Modifier.padding(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(account.name, style = MaterialTheme.typography.titleMedium)
                    if (account.email.isNotBlank()) {
                        Text(
                            account.displayIdentity(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Switch(
                    checked = account.enabled,
                    onCheckedChange = onEnabledChange,
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = when (account.tokenStatus) {
                        CodexTokenStatus.AVAILABLE -> stringResource(R.string.codex_token_available)
                        CodexTokenStatus.EXPIRED -> stringResource(R.string.codex_token_expired)
                        CodexTokenStatus.INVALID -> stringResource(R.string.codex_token_unavailable)
                        CodexTokenStatus.UNKNOWN -> stringResource(R.string.codex_token_not_checked)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = when (account.tokenStatus) {
                        CodexTokenStatus.AVAILABLE -> MaterialTheme.colorScheme.primary
                        CodexTokenStatus.INVALID, CodexTokenStatus.EXPIRED -> MaterialTheme.colorScheme.error
                        CodexTokenStatus.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                if (account.isKnownFreePlan()) {
                    Text(
                        text = "· ${stringResource(R.string.codex_free_plan)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            account.usage?.primary?.let {
                CodexUsageRow(
                    window = it,
                    fallbackName = stringResource(R.string.codex_five_hour_limit),
                )
            }
            account.usage?.secondary?.let {
                CodexUsageRow(
                    window = it,
                    fallbackName = stringResource(R.string.codex_weekly_limit),
                )
            }

            account.usage?.let {
                Text(stringResource(R.string.codex_updated, RESET_FORMAT.format(Instant.ofEpochMilli(it.updatedAt))),
                    style = MaterialTheme.typography.labelSmall)
            }
            HorizontalDivider()
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onRefresh) {
                    Text(stringResource(R.string.codex_refresh))
                }
                TextButton(onClick = onDevice) { Text(stringResource(R.string.codex_device)) }
                TextButton(onClick = onReauthenticate) {
                    Text(stringResource(R.string.codex_reauthenticate))
                }
                TextButton(onClick = { showDeleteConfirmation = true }) {
                    Text(
                        stringResource(R.string.delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun CodexUsageRow(
    window: CodexUsageWindow,
    fallbackName: String,
) {
    val remaining = (100.0 - window.usedPercent).coerceIn(0.0, 100.0)
    val name = when (window.windowMinutes) {
        300L -> stringResource(R.string.codex_five_hour_limit)
        10_080L -> stringResource(R.string.codex_weekly_limit)
        43_200L -> stringResource(R.string.codex_monthly_limit)
        null -> fallbackName
        else -> stringResource(R.string.codex_minute_limit, window.windowMinutes)
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(name, style = MaterialTheme.typography.bodyMedium)
            Text(
                stringResource(R.string.codex_percent_remaining, remaining.roundToInt()),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        LinearProgressIndicator(
            progress = { (remaining / 100.0).toFloat() },
            modifier = Modifier.fillMaxWidth(),
        )
        window.resetsAt?.let { epochSeconds ->
            Text(
                text = stringResource(
                    R.string.codex_resets_at,
                    RESET_FORMAT.format(Instant.ofEpochSecond(epochSeconds)),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val RESET_FORMAT: DateTimeFormatter = DateTimeFormatter
    .ofPattern("yyyy-MM-dd HH:mm")
    .withZone(ZoneId.systemDefault())

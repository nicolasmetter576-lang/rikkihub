package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.ButtonDefaults
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.Spacer
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.hugeicons.stroke.Play
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.stroke.Stop
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.service.WebServerController
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.permission.PermissionLocalNetwork
import me.rerere.rikkihub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkihub.ui.components.ui.permission.PermissionNotification
import me.rerere.rikkihub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.web.WebServerManager
import me.rerere.rikkihub.web.WebServerState
import org.koin.compose.koinInject

internal fun Settings.webControlEnabled(
    @StringRes key: Int?,
    server: WebServerState,
    password: String = webServerAccessPassword,
): Boolean = when (key) {
    R.string.setting_page_web_server_port,
    R.string.setting_page_web_server_localhost_only,
    R.string.setting_page_web_server_https -> !server.isRunning && !server.isLoading
    R.string.setting_page_web_server_mdns_enabled -> !webServerLocalhostOnly
    R.string.setting_page_web_server_jwt_enable -> webServerJwtEnabled || password.isNotBlank()
    else -> true
}

@Composable
fun SettingWebPage() {
    val webServerManager: WebServerManager = koinInject()
    val serverController: WebServerController = koinInject()
    val settingsStore: SettingsStore = koinInject()
    val settings = LocalSettings.current
    val serverState by webServerManager.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val toaster = LocalToaster.current
    val copiedText = stringResource(R.string.copied)
    var portText by remember(settings.webServerPort) {
        mutableStateOf(settings.webServerPort.toString())
    }
    // Not keyed on the stored value: a save landing mid-typing must not reset text and cursor.
    var accessPasswordText by remember { mutableStateOf(settings.webServerAccessPassword) }
    var passwordVisible by remember {
        mutableStateOf(false)
    }

    var rotationFingerprint by remember { mutableStateOf<String?>(null) }
    rotationFingerprint?.let { fingerprint ->
        AlertDialog(
            onDismissRequest = { rotationFingerprint = null },
            title = { Text(stringResource(R.string.web_tls_rotate)) },
            text = { Text(stringResource(R.string.web_tls_rotate_description)) },
            confirmButton = { TextButton(onClick = {
                rotationFingerprint = null
                webServerManager.rotateCertificate(fingerprint)
            }) { Text(stringResource(R.string.web_tls_rotate)) } },
            dismissButton = { TextButton(onClick = { rotationFingerprint = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    val permissionState = rememberPermissionState(
        permissions = buildSet {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(PermissionNotification)
            }
            if (Build.VERSION.SDK_INT >= 37 && !settings.webServerLocalhostOnly) {
                add(PermissionLocalNetwork)
            }
        },
    )
    PermissionManager(permissionState = permissionState)

    var pendingStart by remember { mutableStateOf(false) }

    fun startWebServer() {
        scope.launch {
            when (val result = serverController.start()) {
                WebServerController.Result.MissingPermission -> {
                    pendingStart = true
                    permissionState.requestPermissions()
                }
                is WebServerController.Result.Failed ->
                    toaster.show(result.reason ?: context.getString(R.string.assistive_web_failed))
                else -> Unit
            }
        }
    }

    LaunchedEffect(permissionState.allPermissionsGranted) {
        if (pendingStart && permissionState.allPermissionsGranted) {
            pendingStart = false
            startWebServer()
        }
    }

    fun copyUrl(url: String) {
        clipboardManager.setText(AnnotatedString(url))
        toaster.show(copiedText)
    }

    Scaffold(
        topBar = {
            AppTopBar(
                title = { Text(stringResource(R.string.setting_page_web_server)) },
                navigationIcon = { BackButton() },
            )
        },
        bottomBar = {
            Row(
                modifier = Modifier.fillMaxWidth().navigationBarsPadding().imePadding()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                val face = LocalFinishes.current
                Button(
                    onClick = {
                        if (serverState.isRunning) {
                            scope.launch { serverController.stop() }
                        } else if (permissionState.allPermissionsGranted) {
                            startWebServer()
                        } else {
                            pendingStart = true
                            permissionState.requestPermissions()
                        }
                    },
                    enabled = !serverState.isLoading,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (serverState.isRunning) MaterialTheme.colorScheme.errorContainer else face.action,
                        contentColor = if (serverState.isRunning) MaterialTheme.colorScheme.onErrorContainer else face.actionInk,
                    ),
                ) {
                    if (serverState.isLoading) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            imageVector = if (serverState.isRunning) HugeIcons.Stop else HugeIcons.Play,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(if (serverState.isRunning) R.string.setting_page_web_server_stop
                        else R.string.setting_page_web_server_start))
                }
            }
        },
        containerColor = LocalFinishes.current.linen,
    ) { innerPadding ->
        LazyColumn(
            state = rememberSettingSearchListState(Screen.SettingWeb),
            modifier = Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding),
            contentPadding = PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                CardGroup(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                ) {
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_web_server_port)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_web_server_port_desc)) },
                        trailingContent = {
                            OutlinedTextField(
                                value = portText,
                                onValueChange = { value ->
                                    portText = value.filter { it.isDigit() }
                                    val port = portText.toIntOrNull()
                                    if (port != null && port in 1024..65535) {
                                        scope.launch {
                                            settingsStore.tryUpdate { it.copy(webServerPort = port) }
                                        }
                                    }
                                },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                isError = portText.toIntOrNull()?.let { it !in 1024..65535 } ?: true,
                                modifier = Modifier.width(100.dp),
                                enabled = settings.webControlEnabled(R.string.setting_page_web_server_port, serverState),
                            )
                        },
                        searchKey = R.string.setting_page_web_server_port,
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_web_server_localhost_only)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_web_server_localhost_only_desc)) },
                        trailingContent = {
                            Switch(
                                contentDescription = stringResource(R.string.setting_page_web_server_localhost_only),
                                checked = settings.webServerLocalhostOnly,
                                onCheckedChange = { checked ->
                                    scope.launch {
                                        settingsStore.tryUpdate {
                                            it.copy(webServerLocalhostOnly = checked)
                                        }
                                    }
                                },
                                // 运行中不允许切换 需重启服务生效
                                enabled = settings.webControlEnabled(R.string.setting_page_web_server_localhost_only, serverState),
                            )
                        },
                        searchKey = R.string.setting_page_web_server_localhost_only,
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_web_server_mdns_enabled)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_web_server_mdns_enabled_desc)) },
                        trailingContent = {
                            Switch(
                                contentDescription = stringResource(R.string.setting_page_web_server_mdns_enabled),
                                checked = settings.webServerMdnsEnabled,
                                onCheckedChange = { checked ->
                                    scope.launch {
                                        settingsStore.tryUpdate {
                                            it.copy(webServerMdnsEnabled = checked)
                                        }
                                    }
                                },
                                enabled = settings.webControlEnabled(R.string.setting_page_web_server_mdns_enabled, serverState),
                            )
                        },
                        searchKey = R.string.setting_page_web_server_mdns_enabled,
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_web_server_https)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_web_server_https_desc)) },
                        trailingContent = {
                            Switch(
                                contentDescription = stringResource(R.string.setting_page_web_server_https),
                                checked = settings.webServerHttpsEnabled,
                                onCheckedChange = { checked ->
                                    scope.launch {
                                        settingsStore.tryUpdate {
                                            it.copy(webServerHttpsEnabled = checked)
                                        }
                                    }
                                },
                                // 运行中不允许切换 需重启服务生效
                                enabled = settings.webControlEnabled(R.string.setting_page_web_server_https, serverState),
                            )
                        },
                        searchKey = R.string.setting_page_web_server_https,
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_web_server_jwt_enable)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_web_server_jwt_enable_desc)) },
                        trailingContent = {
                            Switch(
                                contentDescription = stringResource(R.string.setting_page_web_server_jwt_enable),
                                checked = settings.webServerJwtEnabled,
                                onCheckedChange = { checked ->
                                    scope.launch {
                                        settingsStore.tryUpdate {
                                            it.copy(webServerJwtEnabled = checked)
                                        }
                                    }
                                },
                                enabled = settings.webControlEnabled(R.string.setting_page_web_server_jwt_enable, serverState, accessPasswordText),
                            )
                        },
                        searchKey = R.string.setting_page_web_server_jwt_enable,
                    )
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_page_web_server_password)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_web_server_password_desc)) },
                        searchKey = R.string.setting_page_web_server_password,
                    ) {
                        OutlinedTextField(
                            value = accessPasswordText,
                            onValueChange = { value ->
                                accessPasswordText = value
                                scope.launch {
                                    settingsStore.tryUpdate {
                                        it.copy(
                                            webServerAccessPassword = value,
                                            webServerJwtEnabled = it.webServerJwtEnabled && value.isNotBlank()
                                        )
                                    }
                                }
                            },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = if (passwordVisible) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            trailingIcon = {
                                IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                    Icon(
                                        imageVector = if (passwordVisible) HugeIcons.ViewOff else HugeIcons.View,
                                        contentDescription = stringResource(
                                            if (passwordVisible) R.string.hide_password else R.string.show_password
                                        ),
                                    )
                                }
                            },
                            singleLine = true,
                            isError = settings.webServerJwtEnabled && accessPasswordText.isBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (serverState.isRunning) {
                        val port = serverState.port
                        val scheme = if (serverState.secure) "https" else "http"
                        if (!serverState.localhostOnly) {
                            val lanUrl = "$scheme://${serverState.address ?: "localhost"}:$port"
                            item(
                                onClick = { copyUrl(lanUrl) },
                                headlineContent = { Text(stringResource(R.string.setting_page_web_server_lan_address)) },
                                supportingContent = { Text(lanUrl) },
                                searchKey = R.string.setting_page_web_server_lan_address,
                            )

                            if (serverState.hostname != null) {
                                val mdnsUrl = "$scheme://${serverState.hostname}:$port"
                                item(
                                    onClick = { copyUrl(mdnsUrl) },
                                    headlineContent = { Text(stringResource(R.string.setting_page_web_server_mdns_address)) },
                                    supportingContent = { Text(mdnsUrl) },
                                    searchKey = R.string.setting_page_web_server_mdns_address,
                                )
                            }
                        }

                        val localUrl = "$scheme://localhost:$port"
                        item(
                            onClick = { copyUrl(localUrl) },
                            headlineContent = { Text(stringResource(R.string.setting_page_web_server_local_address)) },
                            supportingContent = { Text(localUrl) },
                            searchKey = R.string.setting_page_web_server_local_address,
                        )
                    }
                    item(
                        headlineContent = {
                            Text(
                                text = stringResource(R.string.setting_page_web_server_address_note),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        },
                        supportingContent = {
                            Text(
                                text = stringResource(R.string.setting_page_web_server_address_note_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                    )
                    serverState.certificateFingerprint?.let { fingerprint ->
                        item(
                            headlineContent = { Text(stringResource(R.string.web_tls_fingerprint)) },
                            supportingContent = { Text(fingerprint) },
                            onClick = { copyUrl(fingerprint) },
                            searchKey = R.string.web_tls_fingerprint,
                        )
                        item(
                            headlineContent = { Text(stringResource(R.string.web_tls_trust_title)) },
                            supportingContent = { Text(stringResource(R.string.web_tls_trust_description)) },
                            searchKey = R.string.web_tls_trust_title,
                        )
                        item(
                            headlineContent = { Text(stringResource(R.string.web_tls_export)) },
                            onClick = {
                                val file = serverState.certificateFilePath?.let(::File) ?: return@item
                                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                val intent = Intent(Intent.ACTION_SEND).apply {
                                    type = "application/x-x509-ca-cert"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(intent, null))
                            },
                            searchKey = R.string.web_tls_export,
                        )
                        item(
                            headlineContent = { Text(stringResource(R.string.web_tls_rotate)) },
                            onClick = { rotationFingerprint = fingerprint },
                            searchKey = R.string.web_tls_rotate,
                        )
                    }
                    if (serverState.error != null) {
                        item(
                            headlineContent = {
                                Text(
                                    text = stringResource(R.string.setting_page_web_server_error),
                                    color = MaterialTheme.colorScheme.error
                                )
                            },
                            supportingContent = {
                                Text(
                                    text = serverState.error ?: "",
                                    color = MaterialTheme.colorScheme.error
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}

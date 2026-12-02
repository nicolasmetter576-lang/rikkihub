package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.StopCircle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.plus
import me.rerere.rikkihub.web.WebServerManager
import org.koin.compose.koinInject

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
            TopAppBar(
                title = { Text(stringResource(R.string.setting_page_web_server)) },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
                expandedHeight = AppTopBarHeight,
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    if (serverState.isLoading) return@ExtendedFloatingActionButton
                    if (!serverState.isRunning) {
                        if (permissionState.allPermissionsGranted) {
                            startWebServer()
                        } else {
                            pendingStart = true
                            permissionState.requestPermissions()
                        }
                    } else {
                        scope.launch { serverController.stop() }
                    }
                },
                icon = {
                    if (serverState.isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 3.dp,
                        )
                    } else {
                        Icon(
                            imageVector = if (serverState.isRunning) HugeIcons.Stop else HugeIcons.Play,
                            contentDescription = null,
                        )
                    }
                },
                text = {
                    Text(
                        if (serverState.isRunning) {
                            stringResource(R.string.setting_page_web_server_stop)
                        } else {
                            stringResource(R.string.setting_page_web_server_start)
                        }
                    )
                },
                containerColor = if (serverState.isRunning) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.primaryContainer
                },
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            state = rememberSettingSearchListState(),
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(8.dp),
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
                            TextField(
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
                                enabled = !serverState.isRunning,
                                shape = CircleShape,
                                colors = TextFieldDefaults.colors(
                                    focusedIndicatorColor = Color.Transparent,
                                    unfocusedIndicatorColor = Color.Transparent,
                                    errorIndicatorColor = Color.Transparent,
                                    disabledIndicatorColor = Color.Transparent
                                )
                            )
                        },
                        searchKey = R.string.setting_page_web_server_port,
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_web_server_localhost_only)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_web_server_localhost_only_desc)) },
                        trailingContent = {
                            Switch(
                                checked = settings.webServerLocalhostOnly,
                                onCheckedChange = { checked ->
                                    scope.launch {
                                        settingsStore.tryUpdate {
                                            it.copy(webServerLocalhostOnly = checked)
                                        }
                                    }
                                },
                                // 运行中不允许切换 需重启服务生效
                                enabled = !serverState.isRunning,
                            )
                        },
                        searchKey = R.string.setting_page_web_server_localhost_only,
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_web_server_mdns_enabled)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_web_server_mdns_enabled_desc)) },
                        trailingContent = {
                            Switch(
                                checked = settings.webServerMdnsEnabled,
                                onCheckedChange = { checked ->
                                    scope.launch {
                                        settingsStore.tryUpdate {
                                            it.copy(webServerMdnsEnabled = checked)
                                        }
                                    }
                                },
                                enabled = !settings.webServerLocalhostOnly,
                            )
                        },
                        searchKey = R.string.setting_page_web_server_mdns_enabled,
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_web_server_https)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_web_server_https_desc)) },
                        trailingContent = {
                            Switch(
                                checked = settings.webServerHttpsEnabled,
                                onCheckedChange = { checked ->
                                    scope.launch {
                                        settingsStore.tryUpdate {
                                            it.copy(webServerHttpsEnabled = checked)
                                        }
                                    }
                                },
                                // 运行中不允许切换 需重启服务生效
                                enabled = !serverState.isRunning,
                            )
                        },
                        searchKey = R.string.setting_page_web_server_https,
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_web_server_jwt_enable)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_web_server_jwt_enable_desc)) },
                        trailingContent = {
                            Switch(
                                checked = settings.webServerJwtEnabled,
                                onCheckedChange = { checked ->
                                    scope.launch {
                                        settingsStore.tryUpdate {
                                            it.copy(webServerJwtEnabled = checked)
                                        }
                                    }
                                },
                                enabled = settings.webServerJwtEnabled || accessPasswordText.isNotBlank(),
                            )
                        },
                        searchKey = R.string.setting_page_web_server_jwt_enable,
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_page_web_server_password)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_web_server_password_desc)) },
                        trailingContent = {
                            TextField(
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
                                            contentDescription = null
                                        )
                                    }
                                },
                                singleLine = true,
                                isError = settings.webServerJwtEnabled && accessPasswordText.isBlank(),
                                modifier = Modifier.width(180.dp),
                                shape = CircleShape,
                                colors = TextFieldDefaults.colors(
                                    focusedIndicatorColor = Color.Transparent,
                                    unfocusedIndicatorColor = Color.Transparent,
                                    errorIndicatorColor = Color.Transparent,
                                    disabledIndicatorColor = Color.Transparent
                                )
                            )
                        },
                        searchKey = R.string.setting_page_web_server_password,
                    )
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

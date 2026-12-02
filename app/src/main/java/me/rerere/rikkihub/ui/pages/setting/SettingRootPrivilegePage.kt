package me.rerere.rikkihub.ui.pages.setting

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.privilege.PrivilegeLocalStore
import me.rerere.rikkihub.data.privilege.PrivilegeService
import me.rerere.rikkihub.data.privilege.RootAuthorization
import me.rerere.rikkihub.service.AssistiveKeepAliveCoordinator
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.plus
import org.koin.compose.koinInject

@Composable
fun SettingRootPrivilegePage() {
    val nav = LocalNavController.current
    val privilege: PrivilegeService = koinInject()
    val localStore: PrivilegeLocalStore = koinInject()
    val coordinator: AssistiveKeepAliveCoordinator = koinInject()
    val config by localStore.state.collectAsStateWithLifecycle()
    val status by privilege.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    LifecycleResumeEffect(Unit) {
        val refresh = scope.launch { privilege.refreshStatus() }
        onPauseOrDispose { refresh.cancel() }
    }

    val authorization = when {
        !config.rootEnabled -> R.string.privilege_root_disabled
        else -> when (status.authorization) {
            RootAuthorization.UNCHECKED -> R.string.privilege_status_unknown
            RootAuthorization.CHECKING -> R.string.privilege_checking
            RootAuthorization.GRANTED -> R.string.privilege_root_granted
            RootAuthorization.UNAVAILABLE -> R.string.privilege_root_unavailable
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.setting_page_root_privilege)) },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
                expandedHeight = AppTopBarHeight,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { padding ->
        LazyColumn(
            state = rememberSettingSearchListState(),
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.sm),
        ) {
            item {
                CardGroup {
                    switchItem(
                        checked = config.rootEnabled,
                        onCheckedChange = { coordinator.setRootEnabled(it) },
                        supportingContent = { Text(stringResource(authorization)) },
                        searchKey = R.string.privilege_root_enabled,
                    ) { Text(stringResource(R.string.privilege_root_enabled)) }
                    item(
                        onClick = if (config.rootEnabled && status.authorization != RootAuthorization.CHECKING) {
                            { coordinator.recheckRoot() }
                        } else null,
                        searchKey = R.string.privilege_root_request,
                    ) { Text(stringResource(R.string.privilege_root_request)) }
                }
            }
            item {
                CardGroup {
                    item(
                        supportingContent = { PrivilegeEffect(status.overlayAllowed) },
                        searchKey = R.string.privilege_overlay_appops,
                    ) { Text(stringResource(R.string.privilege_overlay_appops)) }
                    item(
                        supportingContent = { PrivilegeEffect(status.batteryExempt) },
                        searchKey = R.string.privilege_battery_idle,
                    ) { Text(stringResource(R.string.privilege_battery_idle)) }
                    item(
                        supportingContent = { PrivilegeEffect(status.standbyActive) },
                        searchKey = R.string.privilege_standby_active,
                    ) { Text(stringResource(R.string.privilege_standby_active)) }
                    item(
                        supportingContent = { PrivilegeEffect(status.watchdogRunning) },
                        searchKey = R.string.privilege_watchdog,
                    ) { Text(stringResource(R.string.privilege_watchdog)) }
                }
            }
            item {
                CardGroup {
                    item(
                        onClick = { nav.navigate(Screen.SettingAssistiveBall) },
                        supportingContent = { Text(stringResource(R.string.privilege_assistive_consumer)) },
                        searchKey = R.string.privilege_consumers,
                    ) { Text(stringResource(R.string.privilege_consumers)) }
                }
            }
        }
    }
}

@StringRes
internal fun privilegeEffectLabel(active: Boolean?): Int = when (active) {
    true -> R.string.privilege_status_active
    false -> R.string.privilege_status_inactive
    null -> R.string.privilege_status_unknown
}

@Composable
private fun PrivilegeEffect(active: Boolean?) = Text(stringResource(privilegeEffectLabel(active)))

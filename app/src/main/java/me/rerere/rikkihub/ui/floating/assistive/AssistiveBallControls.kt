package me.rerere.rikkihub.ui.floating.assistive

import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.GlyphIcon
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.privilege.PrivilegeLocalStore
import me.rerere.rikkihub.service.AssistiveKeepAliveCoordinator
import me.rerere.rikkihub.service.accessibility.RikkihubAccessibilityService
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import me.rerere.rikkihub.ui.context.LocalToaster
import org.koin.compose.koinInject

@Composable
internal fun AssistiveBallTopBarButton(enabled: Boolean) {
    val coordinator: AssistiveKeepAliveCoordinator = koinInject()
    val local: PrivilegeLocalStore = koinInject()
    val checked by coordinator.ballEnabled.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var changing by remember { mutableStateOf(false) }
    var confirmStop by rememberSaveable { mutableStateOf(false) }

    IconToggleButton(
        modifier = Modifier.size(36.dp).testTag("chat_topbar_assistive_toggle"),
        checked = checked,
        enabled = enabled && !changing,
        colors = IconButtonDefaults.iconToggleButtonColors(
            checkedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            checkedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        onCheckedChange = { turnOn ->
            changing = true
            val change = coordinator.setBallEnabled(turnOn)
            scope.launch {
                change.join()
                changing = false
                if (!turnOn && !coordinator.ballEnabled.value && RikkihubAccessibilityService.status.value.keepAliveConnected) {
                    toaster.show(
                        message = context.getString(R.string.assistive_accessibility_still_on),
                        action = ToastAction(context.getString(R.string.stop)) { confirmStop = true },
                    )
                }
            }
            val config = local.state.value
            if (turnOn && !Settings.canDrawOverlays(context) && !(config.rootEnabled && config.rootKeepAliveEnabled)) {
                context.requestAssistiveOverlayPermission()
            }
        },
    ) {
        GlyphIcon(
            Glyphs.Window,
            contentDescription = stringResource(if (checked) R.string.assistive_stop_ball else R.string.assistive_enabled),
        )
    }
    if (confirmStop) {
        StopAssistiveDialog(onDismiss = { confirmStop = false })
    }
}

@Composable
internal fun StopAssistiveDialog(onDismiss: () -> Unit) {
    val coordinator: AssistiveKeepAliveCoordinator = koinInject()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.assistive_stop_all)) },
        text = { Text(stringResource(R.string.assistive_stop_all_desc)) },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                coordinator.setBallEnabled(false)
                RikkihubAccessibilityService.activeInstance?.disableSelf()
            }) { Text(stringResource(R.string.stop)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

internal fun Context.requestAssistiveOverlayPermission() {
    val uri = "package:$packageName".toUri()
    try {
        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, uri))
    } catch (_: ActivityNotFoundException) {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
    }
}

package me.rerere.rikkihub.ui.context

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CompletableDeferred
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.ui.RikkaConfirmDialog

@Composable
internal fun ConfirmDetailExit(
    dirty: () -> Boolean,
    discard: () -> Unit,
    busy: () -> Boolean = { false },
) {
    val tablet = LocalTablet.current ?: return
    var wasWide by rememberSaveable { mutableStateOf(false) }
    if (tablet.enabled) SideEffect { wasWide = true }
    if (!tablet.enabled && !wasWide) return
    var decision by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    val changed by rememberUpdatedState(dirty)
    val reset by rememberUpdatedState(discard)
    val waiting by rememberUpdatedState(busy)
    DisposableEffect(tablet) {
        val check: suspend () -> Boolean = {
            if (waiting()) {
                tablet.message(R.string.tablet_wait)
                false
            } else if (!changed()) true else {
                val response = CompletableDeferred<Boolean>()
                decision = response
                try {
                    response.await().also { if (it) reset() }
                } finally {
                    decision = null
                }
            }
        }
        tablet.beforeDetailLeave = check
        onDispose {
            if (tablet.beforeDetailLeave === check) tablet.beforeDetailLeave = null
            decision?.complete(false)
        }
    }
    decision?.let { request ->
        RikkaConfirmDialog(
            show = true,
            title = stringResource(R.string.workspace_device_files_discard_changes),
            confirmText = stringResource(R.string.workspace_editor_discard),
            dismissText = stringResource(R.string.cancel),
            onConfirm = { request.complete(true) },
            onDismiss = { request.complete(false) },
        ) { Text(stringResource(R.string.workspace_device_files_discard_changes_body)) }
    }
}

package me.rerere.rikkihub.ui.context

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.UriHandler
import androidx.core.net.toUri
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.workspace.WorkspaceImageContext
import me.rerere.rikkihub.data.workspace.WorkspaceLinkRef
import me.rerere.rikkihub.data.workspace.WorkspaceLinkRefs
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.components.ui.toast.ToasterState
import me.rerere.rikkihub.utils.writeClipboardText

private val URI_SCHEME_EXTRACT_REGEX = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")

internal class SafeUriHandler(
    private val context: Context,
    private val toaster: ToasterState,
    private val workspaceProvider: () -> WorkspaceImageContext? = { null },
    private val workspaceLinkOpener: (() -> ((WorkspaceLinkRef) -> Unit)?) = { null },
) : UriHandler {

    override fun openUri(uri: String) {
        val trimmed = WorkspaceLinkRefs.unwrapLinkTarget(uri)
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.any { it.code < 0x20 }) {
            return
        }

        WorkspaceLinkRefs.extractFreehandExchangePath(trimmed)?.let { ephemeralPath ->
            showPathNotice(
                messageRes = R.string.link_freehand_exchange_ephemeral,
                copyTarget = ephemeralPath,
            )
            return
        }

        val workspace = workspaceProvider()
        val opener = workspaceLinkOpener()
        if (workspace != null && opener != null) {
            WorkspaceLinkRefs.parse(trimmed, workspace.cwd)?.let { ref ->
                opener(ref)
                return
            }
        }

        val scheme = URI_SCHEME_EXTRACT_REGEX.find(trimmed)?.groupValues?.get(1)?.lowercase()
        when {
            scheme == null && trimmed.startsWith("www.", ignoreCase = true) -> {
                launchExternalIntent("https://$trimmed", browsable = true)
            }

            WorkspaceLinkRefs.looksLikeWorkspacePath(trimmed) -> {
                showPathNotice(
                    messageRes = R.string.link_workspace_unbound,
                    copyTarget = WorkspaceLinkRefs.readableLocalPath(trimmed),
                )
            }

            scheme == "file" || (
                scheme == null && (
                    trimmed.startsWith("/") ||
                        trimmed.startsWith("./") ||
                        trimmed.startsWith("../") ||
                        '\\' in trimmed
                    )
                ) -> {
                showPathNotice(
                    messageRes = R.string.link_local_file_blocked,
                    copyTarget = WorkspaceLinkRefs.readableLocalPath(trimmed),
                )
            }

            scheme == "http" || scheme == "https" -> {
                launchExternalIntent(trimmed, browsable = true)
            }

            scheme == "mailto" || scheme == "tel" -> {
                launchExternalIntent(trimmed, browsable = false)
            }

            else -> {
                toaster.show(
                    message = context.getString(R.string.link_scheme_unsupported),
                    type = ToastType.Info,
                )
            }
        }
    }

    private fun launchExternalIntent(url: String, browsable: Boolean) {
        runCatching {
            val parsed = if (browsable) url.toUri().normalizeScheme() else url.toUri()
            val intent = Intent(Intent.ACTION_VIEW, parsed).apply {
                if (browsable) addCategory(Intent.CATEGORY_BROWSABLE)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure {
            toaster.show(
                message = context.getString(R.string.file_manager_open_failed),
                type = ToastType.Error,
            )
        }
    }

    private fun showPathNotice(messageRes: Int, copyTarget: String) {
        toaster.show(
            message = context.getString(messageRes),
            type = ToastType.Info,
            action = ToastAction(context.getString(R.string.workspace_copy_path)) {
                context.writeClipboardText(copyTarget)
                toaster.show(
                    message = context.getString(R.string.workspace_path_copied),
                    type = ToastType.Success,
                )
            },
        )
    }
}

@Composable
internal fun rememberSafeUriHandler(
    toaster: ToasterState = LocalToaster.current,
    workspaceContext: WorkspaceImageContext? = null,
    onOpenWorkspaceLink: ((WorkspaceLinkRef) -> Unit)? = null,
): UriHandler {
    val context = LocalContext.current
    val latestWorkspace by rememberUpdatedState(workspaceContext)
    val latestOpener by rememberUpdatedState(onOpenWorkspaceLink)
    return remember(context, toaster) {
        SafeUriHandler(
            context = context,
            toaster = toaster,
            workspaceProvider = { latestWorkspace },
            workspaceLinkOpener = { latestOpener },
        )
    }
}

package me.rerere.rikkihub.ui.components.ui

import android.content.ClipData
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.service.ChatError
import me.rerere.rikkihub.service.ChatErrorSolution
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.utils.copyMessageToClipboard
import kotlin.uuid.Uuid

internal fun workspaceErrorResource(message: String?): Int? = when (message) {
    "WORKSPACE_CHANGED" -> R.string.workspace_send_changed
    "WORKSPACE_CWD_CHANGED" -> R.string.workspace_directory_changed
    "ATTACHED_SEND_CHANGED", "ATTACHED_SEND_STALE" -> R.string.workspace_review_changed
    "CONTEXT_CHANGED", "HISTORY_CHOICE" -> R.string.context_preview_stale
    "ASSISTANT_CHANGED", "BRANCH_CHANGED", "CLI_CHANGED", "CLI selection changed" -> R.string.agy_queue_target_changed
    "Antigravity 未回放原会话的消息，本轮未发送。请稍后重试。" -> R.string.workspace_replay_empty
    "Antigravity 返回的工作目录不一致，本轮未发送。", "Antigravity 返回的会话或目录不一致，本轮未发送。" ->
        R.string.workspace_session_mismatch
    "原会话已关闭，本轮未发送。", "Antigravity 原会话已关闭，本轮未发送。" -> R.string.workspace_session_closed
    "原会话仍在使用，请等待当前操作完成。", "原会话仍在使用，请稍后重试。" -> R.string.workspace_session_busy
    "Antigravity 暂不支持恢复原会话，本轮未发送。", "原会话缺少已核验的历史，本轮未发送。" ->
        R.string.workspace_resume_unavailable
    "暂时无法确认 Antigravity 登录状态。" -> R.string.workspace_login_unknown
    "原来的 Antigravity 安装暂不可用。" -> R.string.workspace_install_unavailable
    "本次内容无法放入模型的上下文，未收到答复。请精简前文或减少本次材料后再试。" -> R.string.workspace_input_too_large
    "当前 Antigravity 无法连接工作区工具。" -> R.string.workspace_tools_unavailable
    else -> null
}

@Composable
fun ErrorCardsDisplay(
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    modifier: Modifier = Modifier,
    onCompressAndRetry: (conversationId: Uuid) -> Unit = {},
) {
    AnimatedVisibility(
        visible = errors.isNotEmpty(),
        modifier = modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
        exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.End,
        ) {
            // 清除全部按钮（当有多个错误时显示）
            if (errors.size > 1) {
                Surface(
                    onClick = onClearAllErrors,
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.8f),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = HugeIcons.Delete01,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Text(
                            text = stringResource(R.string.chat_page_clear_all_errors),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }

            // 错误卡片列表
            errors.forEach { error ->
                ErrorCard(
                    error = error,
                    onDismiss = { onDismissError(error.id) },
                    // 错误卡片对所有会话可见：重试的是出错的那个会话，不是当前页面
                    onCompressAndRetry = error.conversationId?.let { conversationId ->
                        {
                            onDismissError(error.id)
                            onCompressAndRetry(conversationId)
                        }
                    },
                )
            }
        }
    }
}

@Composable
fun ErrorCard(
    error: ChatError,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onCompressAndRetry: (() -> Unit)? = null,
) {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val pending = error.error as? ChatService.PendingReplySave
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()
    val checkFastModelSettings = stringResource(R.string.chat_page_check_fast_model_settings)
    val linkColor = MaterialTheme.colorScheme.primary
    val message = workspaceErrorResource(error.error.message)?.let { stringResource(it) }
        ?: error.error.message ?: stringResource(R.string.error_unknown)

    LaunchedEffect(error.id) {
        if (pending != null || error.solution == ChatErrorSolution.CompressAndRetry) return@LaunchedEffect
        delay(5000)
        onDismiss()
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        shadowElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (error.title != null) {
                    Text(
                        text = error.title,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        maxLines = if (pending != null) Int.MAX_VALUE else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f),
                    overflow = TextOverflow.Ellipsis,
                )
                val cliFix = error.error as? me.rerere.rikkihub.service.CliTurnException
                if (cliFix != null) {
                    val label = stringResource(
                        when (cliFix.solution) {
                            ChatErrorSolution.CliInstall -> R.string.cli_install
                            ChatErrorSolution.CliLogin -> R.string.cli_login
                            ChatErrorSolution.WorkspaceDetail -> R.string.cli_open_workspace
                            ChatErrorSolution.CheckFastModelSettings -> R.string.chat_page_check_fast_model_settings
                            ChatErrorSolution.CompressAndRetry -> R.string.chat_page_compress_and_retry
                        }
                    )
                    Text(
                        text = buildAnnotatedString {
                            withLink(
                                LinkAnnotation.Clickable(
                                    tag = "cli_fix",
                                    styles = TextLinkStyles(
                                        style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
                                    ),
                                    linkInteractionListener = {
                                        when (cliFix.solution) {
                                            ChatErrorSolution.WorkspaceDetail ->
                                                navController.navigate(Screen.WorkspaceDetail(cliFix.workspaceId))
                                            else ->
                                                navController.navigate(Screen.WorkspaceTerminal(cliFix.workspaceId, cliFix.command.ifBlank { null }))
                                        }
                                    },
                                )
                            ) { append(label) }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                    )
                }
                if (error.solution == ChatErrorSolution.CompressAndRetry && onCompressAndRetry != null) {
                    val label = stringResource(R.string.chat_page_compress_and_retry)
                    Text(
                        text = buildAnnotatedString {
                            withLink(
                                LinkAnnotation.Clickable(
                                    tag = "compress_and_retry",
                                    styles = TextLinkStyles(
                                        style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
                                    ),
                                    linkInteractionListener = { onCompressAndRetry() },
                                )
                            ) { append(label) }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        modifier = Modifier.testTag("error_compress_and_retry"),
                    )
                }
                if (error.solution == ChatErrorSolution.CheckFastModelSettings) {
                    Text(
                        text = buildAnnotatedString {
                            withLink(
                                LinkAnnotation.Clickable(
                                    tag = "check_fast_model_settings",
                                    styles = TextLinkStyles(
                                        style = SpanStyle(
                                            color = linkColor,
                                            textDecoration = TextDecoration.Underline,
                                        )
                                    ),
                                    linkInteractionListener = {
                                        navController.navigate(Screen.SettingModels)
                                    },
                                )
                            ) {
                                append(checkFastModelSettings)
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(
                onClick = {
                    if (pending != null) {
                        context.copyMessageToClipboard(pending.reply)
                    } else scope.launch {
                        clipboard.setClipEntry(
                            ClipEntry(
                                clipData = ClipData.newPlainText("Error", message)
                            )
                        )
                    }
                },
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Copy01,
                    contentDescription = if (pending != null) stringResource(R.string.history_reply_copy) else "Copy error message",
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(18.dp),
                )
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Cancel01,
                    contentDescription = stringResource(R.string.chat_page_dismiss_error),
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

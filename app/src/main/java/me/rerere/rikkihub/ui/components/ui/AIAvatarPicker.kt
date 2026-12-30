package me.rerere.rikkihub.ui.components.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.ai.provider.AIAvatar
import me.rerere.ai.provider.BUILTIN_AI_ICON_KEYS
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Edit03
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.files.AIAvatarFiles
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.ui.components.crop.ImageCropDialog
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import org.koin.compose.koinInject

private val QUICK_AVATAR_EMOJIS = listOf(
    "🤖", "✨", "🧠", "⚡", "🔥", "🌟", "🎯", "🛠️", "📚", "🎨", "🧪", "🚀"
)

@Composable
internal fun AIAvatarEditorRow(
    name: String,
    avatar: AIAvatar?,
    providerAvatar: AIAvatar? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val missing = remember(context, avatar) { isAIAvatarImageMissing(context, avatar) }
    val statusText = when {
        missing -> stringResource(R.string.ai_avatar_missing_image)
        avatar == null -> stringResource(R.string.ai_avatar_default_auto)
        avatar.kind == AIAvatar.KIND_IMAGE -> stringResource(R.string.ai_avatar_current_image)
        avatar.kind == AIAvatar.KIND_EMOJI -> avatar.emojiOrNull ?: stringResource(R.string.ai_avatar_default_auto)
        avatar.kind == AIAvatar.KIND_ICON -> avatar.iconKeyOrNull
            ?.substringBeforeLast('.')
            ?.removeSuffix("-color")
            ?: stringResource(R.string.ai_avatar_current_icon)
        else -> stringResource(R.string.ai_avatar_default_auto)
    }

    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AutoAIIcon(
                name = name,
                avatar = avatar,
                providerAvatar = providerAvatar,
                modifier = Modifier.size(36.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.ai_avatar_edit),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (missing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(HugeIcons.Edit03, contentDescription = stringResource(R.string.ai_avatar_edit), modifier = Modifier.size(18.dp))
        }
    }
}

/**
 * 在页面级无条件注册选图 launcher，避免条件弹窗/Sheet 内注册导致返回丢回调；
 * 同时捕获 ActivityNotFoundException，无图库/文档选择器设备不崩溃。
 */
@Composable
internal fun rememberAIAvatarImagePicker(): ((Uri) -> Unit) -> Unit {
    val toaster = LocalToaster.current
    val unavailableText = stringResource(R.string.ai_avatar_picker_unavailable)
    var onPicked by remember { mutableStateOf<((Uri) -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        val callback = onPicked
        onPicked = null
        if (uri != null) {
            callback?.invoke(uri)
        }
    }
    return remember(launcher, toaster, unavailableText) {
        { callback ->
            onPicked = callback
            runCatching {
                launcher.launch("image/*")
            }.onFailure {
                onPicked = null
                toaster.show(unavailableText, type = ToastType.Error)
            }
        }
    }
}

/**
 * 供应商/模型头像单屏紧凑选择器：
 * 支持选图裁剪（正方形 512px PNG）、输入/点选 Emoji、搜索选择内置图标、一键恢复默认。
 * [onPickImage] 须由页面级 [rememberAIAvatarImagePicker] 传入。
 * [onCommit] 返回 true 表示已持久化提交成功，false 表示提交失败（新建的图片将进入延迟清理）。
 */
@Composable
internal fun AIAvatarPickerSheet(
    name: String,
    currentAvatar: AIAvatar?,
    providerAvatar: AIAvatar? = null,
    releaseLeaseOnCommit: Boolean = true,
    onPickImage: ((Uri) -> Unit) -> Unit,
    onDismiss: () -> Unit,
    onCommit: suspend (AIAvatar?) -> Boolean,
) {
    val context = LocalContext.current
    val filesManager = koinInject<FilesManager>()
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()

    var pendingCropUri by remember { mutableStateOf<Uri?>(null) }
    var saving by remember { mutableStateOf(false) }
    var emojiInput by remember(currentAvatar) {
        mutableStateOf(currentAvatar?.emojiOrNull.orEmpty())
    }
    var iconQuery by remember { mutableStateOf("") }
    val missingImage = remember(context, currentAvatar) {
        isAIAvatarImageMissing(context, currentAvatar)
    }

    val saveFailedText = stringResource(R.string.ai_avatar_save_failed)

    val filteredIcons = remember(iconQuery) {
        val needle = iconQuery.trim().lowercase()
        if (needle.isEmpty()) BUILTIN_AI_ICON_KEYS.toList()
        else BUILTIN_AI_ICON_KEYS.filter { it.lowercase().contains(needle) }
    }

    fun applyAvatar(next: AIAvatar?) {
        if (saving) return
        scope.launch {
            saving = true
            try {
                val committed = onCommit(next)
                if (committed) {
                    onDismiss()
                } else {
                    toaster.show(saveFailedText, type = ToastType.Error)
                }
            } finally {
                saving = false
            }
        }
    }

    pendingCropUri?.let { uri ->
        ImageCropDialog(
            image = uri,
            aspectRatio = 1f,
            maxResultSize = AIAvatarFiles.MAX_EDGE,
            busy = saving,
            onDismiss = {
                if (!saving) pendingCropUri = null
            },
            onConfirm = { bitmap ->
                if (saving) return@ImageCropDialog
                scope.launch {
                    saving = true
                    var uploadedRelPath: String? = null
                    try {
                        val entity = AIAvatarFiles.saveBitmap(context, filesManager, bitmap)
                        uploadedRelPath = entity.relativePath
                        val committed = onCommit(AIAvatar.image(entity.relativePath))
                        if (committed) {
                            if (releaseLeaseOnCommit) {
                                filesManager.attachmentLeases.release(entity.relativePath)
                            }
                            pendingCropUri = null
                            onDismiss()
                        } else {
                            filesManager.releaseDedicatedAvatarPaths(
                                listOf(entity.relativePath),
                                reason = "avatar-commit-failed",
                            )
                            filesManager.attachmentLeases.release(entity.relativePath)
                            toaster.show(saveFailedText, type = ToastType.Error)
                        }
                    } catch (_: Exception) {
                        uploadedRelPath?.let { path ->
                            filesManager.releaseDedicatedAvatarPaths(
                                listOf(path),
                                reason = "avatar-commit-failed",
                            )
                            filesManager.attachmentLeases.release(path)
                        }
                        toaster.show(saveFailedText, type = ToastType.Error)
                    } finally {
                        saving = false
                    }
                }
            },
        )
    }

    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Expanded,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )

    ModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 顶部预览 + 恢复默认
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AutoAIIcon(
                    name = name,
                    avatar = currentAvatar,
                    providerAvatar = providerAvatar,
                    modifier = Modifier.size(40.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.ai_avatar_edit),
                        style = MaterialTheme.typography.compactSheetTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (missingImage) {
                        Text(
                            text = stringResource(R.string.ai_avatar_missing_image),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                if (currentAvatar != null) {
                    TextButton(
                        enabled = !saving,
                        onClick = { applyAvatar(null) },
                    ) {
                        Icon(HugeIcons.Refresh03, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text(stringResource(R.string.ai_avatar_reset_default))
                    }
                }
            }

            // 操作条：选图裁剪 + Emoji 输入
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    enabled = !saving,
                    onClick = { onPickImage { uri -> pendingCropUri = uri } },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Icon(HugeIcons.Image02, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.ai_avatar_choose_image))
                }

                val validEmoji = remember(emojiInput) { AIAvatar.emoji(emojiInput).emojiOrNull }
                OutlinedTextField(
                    value = emojiInput,
                    onValueChange = { if (it.length <= AIAvatar.MAX_EMOJI_LENGTH) emojiInput = it },
                    placeholder = { Text(stringResource(R.string.ai_avatar_emoji_placeholder), maxLines = 1) },
                    singleLine = true,
                    enabled = !saving,
                    modifier = Modifier.weight(1f),
                )

                TextButton(
                    enabled = !saving && validEmoji != null,
                    onClick = {
                        validEmoji?.let { applyAvatar(AIAvatar.emoji(it)) }
                    },
                    colors = ButtonDefaults.textButtonColors(),
                ) {
                    Text(stringResource(R.string.ai_avatar_emoji_apply))
                }
            }

            // 常用 Emoji 快捷一行
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                QUICK_AVATAR_EMOJIS.forEach { emoji ->
                    val selected = currentAvatar?.emojiOrNull == emoji
                    Surface(
                        onClick = { if (!saving) applyAvatar(AIAvatar.emoji(emoji)) },
                        shape = CircleShape,
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = if (selected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
                    ) {
                        Box(
                            modifier = Modifier.size(34.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(emoji, style = MaterialTheme.typography.titleSmall)
                        }
                    }
                }
            }

            // 内置图标搜索与网格
            OutlinedTextField(
                value = iconQuery,
                onValueChange = { iconQuery = it },
                placeholder = { Text(stringResource(R.string.ai_avatar_search_icons)) },
                singleLine = true,
                enabled = !saving,
                modifier = Modifier.fillMaxWidth(),
            )

            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 52.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 240.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 12.dp),
            ) {
                items(filteredIcons, key = { it }) { iconKey ->
                    val selected = currentAvatar?.iconKeyOrNull == iconKey
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                        border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = !saving) { applyAvatar(AIAvatar.icon(iconKey)) },
                    ) {
                        Box(
                            modifier = Modifier.padding(8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            BuiltinAIIconAsset(
                                path = iconKey,
                                name = iconKey,
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

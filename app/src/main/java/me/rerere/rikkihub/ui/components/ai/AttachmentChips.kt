package me.rerere.rikkihub.ui.components.ai

import me.rerere.rikkihub.ui.components.ui.FilterChip
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEach
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.imageFacts
import me.rerere.ai.util.reducedFor
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Files02
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Video01
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.hooks.ChatInputState
import org.koin.compose.koinInject
import me.rerere.rikkihub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkihub.ui.components.sketch.SketchDialog
import me.rerere.rikkihub.R
import me.rerere.hugeicons.stroke.PaintBoard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.IconButton
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf

@Composable
internal fun MediaFileInputRow(
    state: ChatInputState,
    originalAllowed: Boolean = false,
    materialTarget: String? = null,
    materialRecipient: String? = null,
    busy: Boolean = false,
    provider: ProviderSetting? = null,
) {
    if (!busy) ImageSendChoice(state)
    val imageSend = LocalSettings.current.displaySetting.imageSend
    val filesManager: FilesManager = koinInject()
    val scope = rememberCoroutineScope()

    var choosingTarget by remember(state, materialTarget, busy) { mutableStateOf<UIMessagePart?>(null) }
    choosingTarget?.takeIf { it in state.messageContent && state.materialTarget(it) != null }?.let { part ->
        AlertDialog(
            onDismissRequest = { choosingTarget = null },
            title = { Text(stringResource(R.string.collab_reselect)) },
            text = {
                Column {
                    if (materialTarget != null && materialRecipient != null) {
                        TextButton(onClick = {
                            state.targetMaterial(part, materialTarget)
                            choosingTarget = null
                        }) { Text(stringResource(R.string.collab_only, materialRecipient)) }
                    }
                    TextButton(onClick = {
                        state.targetMaterial(part, null)
                        choosingTarget = null
                    }) { Text(stringResource(R.string.collab_main)) }
                }
            },
            confirmButton = {
                TextButton(onClick = { choosingTarget = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    val managedFiles by filesManager.observe().collectAsStateWithLifecycle(initialValue = emptyList())
    val displayNameByRelativePath = remember(managedFiles) {
        managedFiles.associate { it.relativePath to it.displayName }
    }
    val displayNameByFileName = remember(managedFiles) {
        managedFiles.associate { it.relativePath.substringAfterLast('/') to it.displayName }
    }

    fun removePart(part: UIMessagePart, url: String) {
        if (busy) return
        state.messageContent = state.messageContent.filterNot { it == part }
        if (state.shouldDeleteFileOnRemove(part)) {
            scope.launch(Dispatchers.IO) {
                filesManager.deleteChatFiles(listOf(url.toUri()))
            }
        }
    }

    // 正在哪张图片上画，非空时显示画板
    var drawingOn by remember { mutableStateOf<UIMessagePart.Image?>(null) }
    drawingOn?.let { part ->
        SketchDialog(
            image = part.url.toUri(),
            onDismiss = { drawingOn = null },
            onConfirm = { result ->
                drawingOn = null
                scope.launch {
                    state.savingSketch = true
                    try {
                        val uri = filesManager.createChatFileBySketch(result) ?: return@launch
                        // 画好的图换掉原来那张，位置不变；保存的这会儿原图已经被移走的话就不加了
                        if (part !in state.messageContent) {
                            filesManager.deleteChatFiles(listOf(uri))
                            return@launch
                        }
                        val replacement = UIMessagePart.Image(uri.toString())
                        val target = state.materialTarget(part)
                        state.messageContent = state.messageContent.map { if (it == part) replacement else it }
                        if (target != null) state.targetMaterial(replacement, target)
                        if (state.shouldDeleteFileOnRemove(part)) {
                            launch(Dispatchers.IO) { filesManager.deleteChatFiles(listOf(part.url.toUri())) }
                        }
                    } finally {
                        state.savingSketch = false
                    }
                }
            },
        )
    }

    // 点开预览时从哪张图片开始，非空时显示预览；预览里可以切到画板在当前图片上画
    var previewing by remember { mutableStateOf<UIMessagePart.Image?>(null) }
    previewing?.let { start ->
        val images = state.messageContent.filterIsInstance<UIMessagePart.Image>()
        ImagePreviewDialog(
            images = images.map { it.url },
            initialPage = images.indexOf(start).coerceAtLeast(0),
            onDismissRequest = { previewing = null },
            actions = { page ->
                if (busy) return@ImagePreviewDialog
                val current = images.getOrNull(page)
                if (current != null && (originalAllowed || current.originalDetail)) {
                    FilterChip(
                        selected = current.originalDetail,
                        onClick = {
                            val replacement = current.copy(originalDetail = !current.originalDetail)
                            state.messageContent = state.messageContent.map { if (it === current) replacement else it }
                            previewing = replacement
                        },
                        label = { Text(stringResource(R.string.codex_original)) },
                    )
                }
                val send = current?.send
                if (send != null && !current.originalDetail && !current.url.endsWith(".gif", ignoreCase = true)) {
                    val original = send.compression == null
                    FilterChip(
                        selected = original,
                        onClick = {
                            val replacement = current.copy(send = if (original) imageSend.compressed else imageSend.original)
                            state.messageContent = state.messageContent.map { if (it === current) replacement else it }
                            if (start === current) previewing = replacement
                        },
                        label = { Text(stringResource(R.string.image_send_original)) },
                    )
                }
                IconButton(
                    onClick = {
                        previewing = null
                        drawingOn = images.getOrNull(page)
                    }
                ) {
                    Icon(
                        imageVector = HugeIcons.PaintBoard,
                        contentDescription = stringResource(R.string.sketch_draw_on_image),
                        tint = Color.White,
                    )
                }
            },
        )
    }

    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 6.dp)
            .horizontalScroll(rememberScrollState())
    ) {
        state.messageContent.fastForEach { part ->
            val target = state.materialTarget(part)
            val canRoute = !state.isEditing() && (part is UIMessagePart.Image || part is UIMessagePart.Document)
            val destination: (@Composable () -> Unit)? = if (canRoute && (materialTarget != null || target != null)) {
                {
                    val label = when {
                        target == null -> stringResource(R.string.collab_main)
                        target != materialTarget || materialRecipient == null -> stringResource(R.string.collab_reselect)
                        else -> stringResource(R.string.collab_only, materialRecipient)
                    }
                    Surface(
                        onClick = {
                            if (target == null) state.targetMaterial(part, materialTarget)
                            else choosingTarget = part
                        },
                        enabled = !busy,
                        color = if (target == null) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            label, Modifier.widthIn(max = 130.dp).padding(horizontal = 8.dp, vertical = 8.dp),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            } else null
            when (part) {
                is UIMessagePart.Image -> {
                    AttachmentChip(
                        note = part.sendNote(provider),
                        title = attachmentNameFromUrl(
                            url = part.url,
                            fallback = "image",
                            displayNameByRelativePath = displayNameByRelativePath,
                            displayNameByFileName = displayNameByFileName
                        ),
                        leading = {
                            Surface(
                                modifier = Modifier.size(34.dp),
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ) {
                                AsyncImage(
                                    model = part.url,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        },
                        onRemove = if (busy) null else ({ removePart(part, part.url) }),
                        onClick = { previewing = part },
                        destination = destination,
                    )
                }

                is UIMessagePart.Video -> {
                    AttachmentChip(
                        title = attachmentNameFromUrl(
                            url = part.url,
                            fallback = "video",
                            displayNameByRelativePath = displayNameByRelativePath,
                            displayNameByFileName = displayNameByFileName
                        ),
                        leading = { AttachmentLeadingIcon(icon = HugeIcons.Video01) },
                        onRemove = if (busy) null else ({ removePart(part, part.url) })
                    )
                }

                is UIMessagePart.Audio -> {
                    AttachmentChip(
                        title = attachmentNameFromUrl(
                            url = part.url,
                            fallback = "audio",
                            displayNameByRelativePath = displayNameByRelativePath,
                            displayNameByFileName = displayNameByFileName
                        ),
                        leading = { AttachmentLeadingIcon(icon = HugeIcons.MusicNote03) },
                        onRemove = if (busy) null else ({ removePart(part, part.url) })
                    )
                }

                is UIMessagePart.Document -> {
                    AttachmentChip(
                        title = attachmentNameFromUrl(
                            url = part.url,
                            fallback = part.fileName,
                            displayNameByRelativePath = displayNameByRelativePath,
                            displayNameByFileName = displayNameByFileName
                        ),
                        leading = { AttachmentLeadingIcon(icon = HugeIcons.Files02) },
                        destination = destination,
                        onRemove = if (busy) null else ({ removePart(part, part.url) })
                    )
                }

                else -> Unit
            }
        }
    }
}

@Composable
private fun UIMessagePart.Image.sendNote(provider: ProviderSetting?): String? {
    val send = send ?: return null
    if (send.compression != null && !originalDetail) return stringResource(R.string.image_send_chip_compressed)
    val reduced by produceState<Pair<Int, Int>?>(null, url, provider) {
        value = provider?.let {
            withContext(Dispatchers.IO) { runCatching { url.localFile()?.imageFacts()?.reducedFor(it) }.getOrNull() }
        }
    }
    return reduced?.let { (width, height) -> stringResource(R.string.image_send_chip_reduced, width, height) }
}

@Composable
private fun AttachmentChip(
    title: String,
    leading: @Composable () -> Unit,
    onRemove: (() -> Unit)?,
    onClick: (() -> Unit)? = null,
    destination: (@Composable () -> Unit)? = null,
    note: String? = null,
) {
    Surface(
        modifier = Modifier
            .clip(RoundedCornerShape(18.dp))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        shape = RoundedCornerShape(18.dp),
        tonalElevation = 1.dp,
        shadowElevation = 0.dp,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
    ) {
        Row(
            modifier = Modifier
                .height(44.dp)
                .padding(start = 8.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            leading()
            Column(Modifier.widthIn(min = 40.dp, max = 180.dp)) {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (note != null) Text(
                    text = note,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            destination?.invoke()
            if (onRemove != null) Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .size(26.dp)
                    .clickable(onClick = onRemove),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = HugeIcons.Cancel01,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun AttachmentLeadingIcon(
    icon: ImageVector,
) {
    Surface(
        modifier = Modifier.size(34.dp),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun attachmentNameFromUrl(
    url: String,
    fallback: String,
    displayNameByRelativePath: Map<String, String>,
    displayNameByFileName: Map<String, String>,
): String {
    val parsed = runCatching { url.toUri() }.getOrNull()
    val relativePath = parsed?.path?.substringAfter("/files/", missingDelimiterValue = "")?.takeIf { it.isNotBlank() }
    if (relativePath != null) {
        displayNameByRelativePath[relativePath]?.let { return it }
    }

    val storedFileName = parsed?.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    if (storedFileName != null) {
        displayNameByFileName[storedFileName]?.let { return it }
        return storedFileName
    }

    return fallback
}

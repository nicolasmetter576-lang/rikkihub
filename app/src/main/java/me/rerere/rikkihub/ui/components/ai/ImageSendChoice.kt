package me.rerere.rikkihub.ui.components.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.ImageFacts
import me.rerere.ai.util.ImageSend
import me.rerere.ai.util.imageFacts
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.ImageOverLimit
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.utils.fileSizeToString
import java.io.File

/** 给新加的图片定下发送方式。超过提示线又设为询问时，一次问完这一批。 */
@Composable
internal fun ImageSendChoice(state: ChatInputState) {
    val setting = LocalSettings.current.displaySetting.imageSend
    // 编辑旧消息时原有的图片保持原来的处理方式
    val undecided = state.messageContent.filterIsInstance<UIMessagePart.Image>()
        .filter { it.send == null && state.shouldDeleteFileOnRemove(it) }
        .map { it.url }
    var tooLarge by remember(state) { mutableStateOf(emptyMap<String, ImageFacts>()) }
    LaunchedEffect(undecided, setting) {
        val files = undecided.associateWith { it.localFile() }
        val over = withContext(Dispatchers.IO) {
            files.mapNotNull { (url, file) -> file?.let(setting::overLimit)?.let { url to it } }.toMap()
        }
        state.chooseImageSend(files.filterValues { it != null }.keys - over.keys, setting.original)
        when (setting.overLimit) {
            ImageOverLimit.ASK -> tooLarge = over
            ImageOverLimit.COMPRESS -> state.chooseImageSend(over.keys, setting.compressed)
            ImageOverLimit.ORIGINAL -> state.chooseImageSend(over.keys, setting.original)
        }
    }

    val asking = tooLarge.filterKeys { it in undecided }
    if (asking.isEmpty()) return
    AlertDialog(
        onDismissRequest = { state.chooseImageSend(asking.keys, setting.compressed) },
        title = { Text(stringResource(R.string.image_send_ask_title)) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                asking.forEach { (url, facts) -> TooLargeImage(url, facts, setting.compressed) }
            }
        },
        confirmButton = {
            TextButton(onClick = { state.chooseImageSend(asking.keys, setting.compressed) }) {
                Text(stringResource(R.string.image_send_compress))
            }
        },
        dismissButton = {
            TextButton(onClick = { state.chooseImageSend(asking.keys, setting.original) }) {
                Text(stringResource(R.string.image_send_original))
            }
        },
    )
}

@Composable
private fun TooLargeImage(url: String, facts: ImageFacts, compressed: ImageSend) {
    // 实际压一遍得出准确大小，结果留在缓存里，发送时直接用
    val after by produceState<Result<ImageFacts?>?>(null, url, compressed) {
        value = withContext(Dispatchers.IO) { runCatching { url.localFile()?.imageFacts(compressed) } }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        AsyncImage(
            model = url,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)),
        )
        Column {
            Text(
                stringResource(R.string.image_send_ask_before, facts.width, facts.height, facts.bytes.fileSizeToString()),
                style = MaterialTheme.typography.bodyMedium,
            )
            val result = after
            val size = result?.getOrNull()
            when {
                result == null -> stringResource(R.string.image_send_ask_measuring)
                size != null ->
                    stringResource(R.string.image_send_ask_after, size.width, size.height, size.bytes.fileSizeToString())
                else -> null
            }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

internal fun String.localFile(): File? =
    takeIf { startsWith("file://") }?.toUri()?.path?.let(::File)?.takeIf(File::isFile)

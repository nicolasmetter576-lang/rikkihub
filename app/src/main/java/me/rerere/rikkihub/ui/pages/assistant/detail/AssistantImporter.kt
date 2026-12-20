package me.rerere.rikkihub.ui.pages.assistant.detail

import androidx.compose.material3.MaterialTheme
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.FilterInputStream
import kotlinx.coroutines.CancellationException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkihub.data.export.readTavernJson
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.character.PresetFormatException
import me.rerere.rikkihub.data.character.PresetPorting
import me.rerere.rikkihub.ui.components.ui.AutoAIIcon

/** 新建助手时导入 SillyTavern 的 Chat Completion 预设（JSON）：预设成为这个助手的提示词与采样参数。角色卡去“设置 → 角色”导入。 */
@Composable
fun AssistantImporter(
    modifier: Modifier = Modifier,
    onPick: (Context, Uri) -> Unit,
) {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onPick(context.applicationContext,uri)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier,
    ) {
        OutlinedButton(onClick = { picker.launch(arrayOf("application/json", "text/plain", "*/*")) },  shape = MaterialTheme.shapes.medium) {
            AutoAIIcon(name = "tavern", modifier = Modifier.padding(end = 8.dp))
            Text(
                stringResource(R.string.assistant_importer_import_preset),
            )
        }
    }
}

internal fun readPreset(context: Context, uri: Uri, progress: (String, Int?) -> Unit): me.rerere.rikkihub.data.character.PresetImport {
    val resolver = context.contentResolver
    var name = ""
    var size = 0L
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            name = cursor.getString(0).orEmpty()
            if (cursor.columnCount > 1 && !cursor.isNull(1)) size = cursor.getLong(1)
        }
    }
    progress(name, null)
    val json = try {
        val input = checkNotNull(resolver.openInputStream(uri))
        object : FilterInputStream(input) {
            private var bytesRead = 0L
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = super.read(buffer, offset, length)
                if (count > 0) {
                    bytesRead += count
                    progress(name, if (size > 0) (100.0 * bytesRead / size).toInt().coerceAtMost(100) else null)
                }
                return count
            }
        }.readTavernJson()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        throw PresetFormatException(context.getString(R.string.assistant_importer_read_json_failed))
    }
    return PresetPorting.import(json, name)
}

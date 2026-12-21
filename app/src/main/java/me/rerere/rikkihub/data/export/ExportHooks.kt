package me.rerere.rikkihub.data.export

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.context.LocalToaster
import java.io.File
import java.io.OutputStream
import kotlin.uuid.Uuid

@Stable
class ExporterState internal constructor(
    val exportToFile: () -> Unit,
    val exportAndShare: () -> Unit,
)

private class ExportSelection : ViewModel() {
    // Capture the chosen data and format, never the Activity or its launcher.
    val pending = mutableMapOf<String, (OutputStream) -> Boolean>()
}

@Composable
fun <T> rememberExporter(data: T, serializer: ExportSerializer<T>): ExporterState {
    val destination = rememberExportDestination()
    return destination(serializer.getExportFileName(data)) { out ->
        out.write(serializer.exportToJson(data).toByteArray())
        false
    }
}

@Composable
internal fun rememberExportDestination(): (String, (OutputStream) -> Boolean) -> ExporterState {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val selection = viewModel { ExportSelection() }
    val key = rememberSaveable { Uuid.random().toString() }

    fun save(action: suspend () -> Unit) {
        selection.viewModelScope.launch {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                toaster.show(context.getString(R.string.chat_page_export_failed))
            }
        }
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val write = selection.pending.remove(key)
        if (uri != null) {
            if (write == null) toaster.show(context.getString(R.string.chat_page_export_failed))
            else save {
                val omitted = withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).buffered().use(write)
                }
                toaster.show(context.getString(
                    if (omitted) R.string.tavern_shared_without_connection else R.string.character_export_done
                ))
            }
        }
    }
    return { name, write ->
        ExporterState(
            exportToFile = {
                selection.pending[key] = write
                try {
                    launcher.launch(name)
                } catch (_: android.content.ActivityNotFoundException) {
                    selection.pending.remove(key)
                    toaster.show(context.getString(R.string.chat_page_export_failed))
                }
            },
            exportAndShare = {
                save {
                    val (file, omitted) = withContext(Dispatchers.IO) { prepareShare(context.cacheDir, name, write) }
                    if (omitted) toaster.show(context.getString(R.string.tavern_shared_without_connection))
                    val stream = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/json"
                        putExtra(Intent.EXTRA_STREAM, stream)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(intent, null))
                }
            },
        )
    }
}

// A recipient may open the first URI after a second share with the same name.
private fun prepareShare(cache: File, name: String, write: (OutputStream) -> Boolean): Pair<File, Boolean> {
    // Some Android choosers show the last URI segment even with a display name.
    val stem = name.removeSuffix(".json").replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_")
        .trim().trim('.').ifBlank { "export" }
    val label = if (stem.length <= 80 || stem.encodeToByteArray().size <= 250) stem
        else stem.take(80).dropLastWhile { it.isHighSurrogate() }
    val directory = File(cache, "export/${Uuid.random()}")
    check(directory.mkdirs())
    val file = File(directory, "$label.json")
    return try {
        file to file.outputStream().buffered().use(write)
    } catch (failure: Exception) {
        file.delete()
        directory.delete()
        throw failure
    }
}

@Stable
class ImporterState<T>(
    private val serializer: ExportSerializer<T>,
    private val context: Context,
    private val scope: CoroutineScope,
    private val openDocumentLauncher: ManagedActivityResultLauncher<Array<String>, Uri?>,
    private val onResult: (Result<T>) -> Unit,
) {
    fun importFromFile() {
        openDocumentLauncher.launch(arrayOf("*/*"))
    }

    internal fun handleUri(uri: Uri) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val fileName = serializer.getUriFileName(context, uri)
                if (fileName != null && !fileName.endsWith(".json", ignoreCase = true)) {
                    return@withContext Result.failure<T>(IllegalArgumentException("Not a JSON file"))
                }
                serializer.import(context, uri)
            }
            onResult(result)
        }
    }
}

@Composable
fun <T> rememberImporter(
    serializer: ExportSerializer<T>,
    onResult: (Result<T>) -> Unit,
): ImporterState<T> {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var pendingState by remember { mutableStateOf<ImporterState<T>?>(null) }

    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { pendingState?.handleUri(it) }
    }

    val state = remember(serializer) {
        ImporterState(
            serializer = serializer,
            context = context,
            scope = scope,
            openDocumentLauncher = openDocumentLauncher,
            onResult = onResult,
        ).also { pendingState = it }
    }

    return state
}

package me.rerere.rikkihub.ui.pages.distill

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillMarkdownService
import me.rerere.rikkihub.data.distill.DistillStyleExport
import me.rerere.rikkihub.data.distill.DistillStyleFilePreview
import me.rerere.rikkihub.data.distill.DistillStyleFiles
import me.rerere.rikkihub.data.distill.DistillStyleImport
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.files.FileUtils
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import org.koin.compose.koinInject
import java.nio.charset.CharacterCodingException
import kotlin.uuid.Uuid

internal class StyleFileSession(
    val files: DistillStyleFiles,
    private val scope: CoroutineScope,
) {
    var visible by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var error by mutableStateOf<Int?>(null)
    var source by mutableStateOf<DistillStyleSummary?>(null)
    var input by mutableStateOf<DistillStyleFilePreview?>(null)
    var output by mutableStateOf<DistillStyleExport?>(null)
    var target by mutableStateOf<DistillStyleSummary?>(null)
    var operationId = Uuid.random().toString()
    var pendingSave: DistillStyleExport? = null
    var choice by mutableStateOf("")

    fun runAction(action: suspend () -> Unit) {
        if (busy) return
        visible = true
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                error = when (failure) {
                    is DistillStyleFiles.NewerVersion -> R.string.distill_file_newer
                    is DistillStyleFiles.EmptyExport -> R.string.distill_file_empty
                    is DistillStyleFiles.StaleStyle -> R.string.distill_file_stale
                    is IllegalArgumentException, is CharacterCodingException -> R.string.distill_file_invalid
                    else -> R.string.distill_file_failure
                }
            } finally {
                busy = false
            }
        }
    }

    fun export(style: DistillStyleSummary, selection: String = "") = runAction {
        source = style
        choice = selection
        input = null
        target = null
        pendingSave = null
        output = null
        output = files.export(style.id, selection == "complete", selection.takeUnless { it.isEmpty() || it == "complete" })
    }

    fun beginImport(load: suspend () -> DistillStyleFilePreview) = runAction {
        source = null
        output = null
        target = null
        input = null
        pendingSave = null
        choice = ""
        operationId = Uuid.random().toString()
        input = load()
    }

    fun close() {
        visible = false
        error = null
        source = null
        target = null
        input = null
        output = null
        pendingSave = null
        operationId = Uuid.random().toString()
    }
}

@Composable
internal fun rememberStyleFilePicker(
    vm: DistillVM,
    styles: List<DistillStyleSummary>,
): ManagedActivityResultLauncher<Array<String>, Uri?> {
    val context = LocalContext.current
    val session = vm.fileSession
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) session.beginImport {
            withContext(Dispatchers.IO) {
                val name = FileUtils.getFileNameFromUri(context, uri) ?: context.getString(R.string.distill_untitled)
                val bytes = checkNotNull(context.contentResolver.openInputStream(uri)).use { stream ->
                    val max = DistillStyleFiles.MAX_FILE_BYTES
                    val buffer = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val read = stream.read(chunk)
                        if (read < 0) break
                        total += read
                        require(total <= max)
                        buffer.write(chunk, 0, read)
                    }
                    buffer.toByteArray()
                }
                DistillStyleFiles.preview(
                    name, bytes.decodeToString(throwOnInvalidSequence = true),
                    context.getString(R.string.distill_candidate_unassigned_badge),
                )
            }
        }
    }
    val onCreated: (Uri?) -> Unit = { uri ->
        val export = session.pendingSave
        session.pendingSave = null
        if (uri != null && export != null) session.runAction {
            withContext(Dispatchers.IO) {
                val bytes = export.contents().encodeToByteArray()
                val resolver = context.contentResolver
                checkNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                resolver.openAssetFileDescriptor(uri, "r")?.use {
                    check(it.length < 0 || it.length == bytes.size.toLong())
                }
            }
            session.close()
            vm.showMessage(context.getString(R.string.distill_saved))
        }
    }
    val createMarkdown = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(DistillMarkdownService.MIME_TYPE), onCreated,
    )
    val createJson = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"), onCreated,
    )
    if (session.visible) {
        val shareStore: DistillMarkdownService = koinInject()
        StyleFileSheet(
            session = session,
            styles = styles,
            onSave = { export ->
                session.pendingSave = export
                val launcher = if (export.markdown != null) createMarkdown else createJson
                runCatching { launcher.launch(export.fileName) }.onFailure {
                    session.pendingSave = null
                    session.error = R.string.distill_file_failure
                }
            },
            onShare = { export ->
                session.runAction {
                    val file = shareStore.writeShareFile(export.fileName) { it.write(export.contents().encodeToByteArray()) }
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = if (export.markdown != null) DistillMarkdownService.MIME_TYPE else "application/json"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, export.fileName)
                        clipData = ClipData.newRawUri(export.fileName, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(intent, export.fileName))
                }
            },
            onImport = { preview ->
                session.runAction {
                    val request = DistillStyleImport(session.operationId, preview, session.target?.id, session.target?.revision)
                    val id = session.files.apply(request)
                    session.close()
                    vm.openStyle(id)
                }
            },
        )
    }
    return picker
}

@Composable
private fun StyleFileSheet(
    session: StyleFileSession,
    styles: List<DistillStyleSummary>,
    onSave: (DistillStyleExport) -> Unit,
    onShare: (DistillStyleExport) -> Unit,
    onImport: (DistillStyleFilePreview) -> Unit,
) {
    val source = session.source
    val input = session.input
    val output = session.output
    val target = session.target
    val document = input?.document ?: output?.document
    val newStyle = stringResource(R.string.distill_candidate_save_as_new)
    val untitled = stringResource(R.string.distill_untitled)
    val unnamed = stringResource(R.string.prompt_page_unnamed)
    var expanded by remember { mutableStateOf(false) }
    ModalBottomSheet(
        onDismissRequest = { if (!session.busy) session.close() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().imePadding()
                .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(if (source == null) R.string.distill_file_import else R.string.distill_file_export),
                style = MaterialTheme.typography.compactSheetTitle,
            )
            if (source != null || input != null) {
                Box {
                    val all = "Markdown · " + stringResource(R.string.distill_file_all)
                    val complete = stringResource(R.string.distill_file_complete)
                    val label = when {
                        source == null -> target?.let { stringResource(R.string.distill_file_replace, it.name.ifBlank { untitled }) } ?: newStyle
                        session.choice.isEmpty() -> all
                        session.choice == "complete" -> complete
                        else -> source.blocks.firstOrNull { it.id == session.choice }
                            ?.let { "Markdown · " + it.title.ifBlank { unnamed } }
                            ?: all
                    }
                    OutlinedButton(onClick = { expanded = true }, enabled = !session.busy) {
                        Text("$label ▾", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        if (source != null) {
                            DropdownMenuItem(text = { Text(all) }, onClick = {
                                expanded = false
                                session.export(source)
                            })
                            DropdownMenuItem(text = { Text(complete) }, onClick = {
                                expanded = false
                                session.export(source, "complete")
                            })
                            source.blocks.forEachIndexed { i, block ->
                                DropdownMenuItem(
                                    text = {
                                        val badge = if (block.enabled) "" else " · " + stringResource(R.string.distill_editor_disabled_badge)
                                        Text("Markdown · ${i + 1}. ${block.title.ifBlank { unnamed }}$badge")
                                    },
                                    enabled = block.hasContent,
                                    onClick = {
                                        expanded = false
                                        session.export(source, block.id)
                                    },
                                )
                            }
                        } else {
                            DropdownMenuItem(text = { Text(newStyle) }, onClick = {
                                expanded = false
                                session.target = null
                                session.operationId = Uuid.random().toString()
                                session.error = null
                            })
                            styles.forEachIndexed { index, style ->
                                DropdownMenuItem(
                                    text = { Text("${index + 1}. " + stringResource(R.string.distill_file_replace, style.name.ifBlank { untitled })) },
                                    onClick = {
                                        expanded = false
                                        session.target = style
                                        session.operationId = Uuid.random().toString()
                                        session.error = null
                                    },
                                )
                            }
                        }
                    }
                }
            }
            if (target != null || output != null) {
                Text(
                    stringResource(if (output != null) R.string.distill_file_privacy else R.string.distill_file_backup),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (session.busy) CircularProgressIndicator(Modifier.size(20.dp))
            session.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (output?.markdown != null) {
                    OutlinedTextField(
                        value = output.markdown,
                        onValueChange = { session.output = output.copy(markdown = it, index = "") },
                        enabled = !session.busy,
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 18,
                    )
                }
                if (document != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val coverBytes = remember(document.cover) {
                            runCatching { document.coverBytes() }.getOrNull()
                        }
                        if (coverBytes != null) {
                            AsyncImage(
                                model = coverBytes,
                                contentDescription = null, modifier = Modifier.size(64.dp, 90.dp),
                            )
                        }
                        Column {
                            Text(document.name.ifBlank { untitled }, style = MaterialTheme.typography.titleMedium)
                            if (document.summary.isNotEmpty()) Text(document.summary)
                            if (document.tags.isNotEmpty()) Text(document.tags.joinToString(" · "))
                            document.sourceMeta.forEach { meta ->
                                val line = listOf(meta.workTitle, meta.author).filter(String::isNotBlank).joinToString(" · ")
                                if (line.isNotEmpty()) Text(line)
                            }
                        }
                    }
                    document.blocks.forEachIndexed { index, block ->
                        val badge = if (block.enabled) "" else " · " + stringResource(R.string.distill_editor_disabled_badge)
                        Text(block.title.ifBlank { unnamed } + badge, style = MaterialTheme.typography.titleSmall)
                        if (output == null) {
                            Text(block.content, style = MaterialTheme.typography.bodyMedium)
                        } else {
                            OutlinedTextField(
                                value = block.content,
                                onValueChange = { content ->
                                    val blocks = document.blocks.toMutableList()
                                    blocks[index] = block.copy(content = content)
                                    session.output = output.copy(document = document.copy(blocks = blocks))
                                },
                                enabled = !session.busy,
                                modifier = Modifier.fillMaxWidth(),
                                maxLines = 8,
                            )
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = session::close, enabled = !session.busy) { Text(stringResource(R.string.cancel)) }
                if (input != null) {
                    Button(onClick = { onImport(input) }, enabled = !session.busy) {
                        Text(stringResource(R.string.distill_file_import))
                    }
                }
                if (output != null) {
                    val enabled = !session.busy && output.markdown?.isBlank() != true
                    TextButton(onClick = { onShare(output) }, enabled = enabled) { Text(stringResource(R.string.share)) }
                    Button(onClick = { onSave(output) }, enabled = enabled) { Text(stringResource(R.string.distill_save)) }
                }
            }
        }
    }
}

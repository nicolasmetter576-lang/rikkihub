package me.rerere.rikkihub.ui.pages.chat

import android.content.Context
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.localFileUrls
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceImageContext
import me.rerere.rikkihub.data.workspace.workspaceImageContext
import me.rerere.rikkihub.ui.components.ai.MediaFileInputRow
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.ui.pages.notes.NoteList
import me.rerere.rikkihub.ui.pages.notes.NotePaste
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.utils.isAllowedFileType
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceManager
import org.koin.compose.koinInject

internal class MaterialLimit(@androidx.annotation.StringRes val reason: Int, private val name: String? = null) : Exception() {
    fun describe(context: Context): String =
        listOfNotNull(name?.substringAfterLast('/')?.substringAfterLast('\\')?.take(80), context.getString(reason))
            .joinToString(" · ")
}

internal data class MaterialRecipient(val identity: String, val key: String, val title: String)

internal class CompanionMaterialDraft(val scope: CoroutineScope) {
    sealed class Addition(val recipient: MaterialRecipient?)
    class PickFiles(recipient: MaterialRecipient?, val mime: String) : Addition(recipient)
    private class AddNotes(recipient: MaterialRecipient?) : Addition(recipient)

    val input = ChatInputState()
    var instructions by mutableStateOf("")
    var visible by mutableStateOf(false)
    var destination by mutableStateOf<MaterialRecipient?>(null)
    var busy by mutableStateOf(false)
    var problem by mutableStateOf<String?>(null)
    var prepared: CompanionMaterial? = null
    var addition by mutableStateOf<Addition?>(null)
    class DocumentRequest(val destination: String?, val recipient: String?)
    var documentRequest by mutableStateOf<DocumentRequest?>(null)
    val pickingDocuments get() = documentRequest != null

    fun hasContent() = !input.isEmpty() || instructions.isNotBlank()

    fun open(request: Addition) {
        if (busy || input.savingSketch || pickingDocuments || addition != null) return
        if (!hasContent()) destination = request.recipient
        // A previous draft keeps its recipient until the user explicitly changes it in the sheet.
        addition = request
        visible = true
    }

    suspend fun pasteNotes(recipient: MaterialRecipient?, paste: NotePaste.Files, isCurrent: () -> Boolean): Boolean {
        if (!isCurrent()) return false
        val request = AddNotes(recipient)
        open(request)
        if (addition !== request) return false
        try {
            // An existing draft can require an explicit change of recipient in MaterialSheet.
            snapshotFlow {
                !visible || addition !== request || !isCurrent() || destination?.key == recipient?.key
            }.first { it }
            if (!visible || addition !== request || !isCurrent() || destination?.key != recipient?.key ||
                busy || pickingDocuments || input.savingSketch
            ) return false
            input.addFiles(paste.documents)
            problem = null
            return true
        } finally {
            if (addition === request) addition = null
        }
    }

    fun clear(files: FilesManager) {
        val urls = input.draftAttachmentFileUrls()
        input.clearInput()
        instructions = ""
        destination = null
        problem = null
        prepared = null
        addition = null
        if (urls.isNotEmpty()) scope.launch(Dispatchers.IO) { files.deleteChatFiles(urls.map { it.toUri() }) }
    }
}

internal data class CompanionMaterial(
    val documents: String,
    val images: List<UIMessagePart.Image>,
    val sources: List<Triple<UIMessagePart, Long, Long>>,
) {
    fun textWith(instructions: String, pasted: String) =
        listOf(instructions, pasted, documents).filter { it.isNotBlank() }.joinToString("\n\n")
}

private val formattedDocuments = mapOf(
    "pdf" to "application/pdf",
    "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "epub" to "application/epub+zip",
)

private fun documentMime(name: String, mime: String): String {
    val extension = name.substringAfterLast('.', "").lowercase()
    if (mime in formattedDocuments.values) return mime
    formattedDocuments[extension]?.let { return it }
    if (extension in setOf("doc", "ppt", "xls", "xlsx") || !isAllowedFileType(name, mime)) {
        throw MaterialLimit(R.string.material_unsupported, name)
    }
    return mime
}

private fun checkSize(name: String, mime: String, bytes: Long) {
    if (bytes <= 0) throw MaterialLimit(R.string.material_empty, name)
    if (mime.startsWith("image/") && mime != "image/svg+xml") {
        if (bytes > CompanionEngine.MAX_MATERIAL_IMAGE_BYTES) throw MaterialLimit(R.string.collab_status_image_limit, name)
    } else if (documentMime(name, mime) in formattedDocuments.values) {
        if (bytes > CompanionEngine.MAX_MATERIAL_IMAGE_BYTES) throw MaterialLimit(R.string.material_document_limit, name)
    } else if (bytes > CompanionEngine.MAX_REQUEST_BYTES) throw MaterialLimit(R.string.collab_status_text_limit, name)
}

/** Validate every source and the aggregate image budget before extracting any document. */
internal suspend fun FilesManager.prepareMaterial(
    parts: List<UIMessagePart>,
    cached: CompanionMaterial? = null,
): CompanionMaterial = withContext(Dispatchers.IO) {
    val root = uploadDir().canonicalFile
    val images = mutableListOf<UIMessagePart.Image>()
    var imageBytes = 0L
    val sources = parts.map { part ->
        val url = when (part) {
            is UIMessagePart.Document -> part.url
            is UIMessagePart.Image -> part.url
            else -> throw MaterialLimit(R.string.material_unsupported)
        }
        val name = (part as? UIMessagePart.Document)?.fileName
        val file = runCatching { url.toUri().toFile().canonicalFile }.getOrNull()
        if (file == null || file.parentFile != root || !file.isFile) {
            throw MaterialLimit(if (name == null) R.string.collab_status_image_missing else R.string.material_missing, name)
        }
        val size = file.length()
        if (part is UIMessagePart.Document) checkSize(part.fileName, part.mime, size)
        if (part is UIMessagePart.Image) {
            if (size <= 0) throw MaterialLimit(R.string.collab_status_image_read)
            imageBytes += size
            if (images.size >= CompanionEngine.MAX_MATERIAL_IMAGES) throw MaterialLimit(R.string.collab_status_image_count)
            if (imageBytes > CompanionEngine.MAX_MATERIAL_IMAGE_BYTES) throw MaterialLimit(R.string.collab_status_image_limit)
            images += part
        }
        Triple(part, size, file.lastModified())
    }
    if (cached != null && cached.sources == sources) return@withContext cached
    val documents = StringBuilder()
    var textBytes = 0L
    for (part in parts.filterIsInstance<UIMessagePart.Document>()) {
        currentCoroutineContext().ensureActive()
        val text = DocumentAsPromptTransformer.readDocumentContent(part.copy(mime = documentMime(part.fileName, part.mime)))
        if (text.isBlank() || text.startsWith("[ERROR,") || '\u0000' in text || '\uFFFD' in text) {
            throw MaterialLimit(R.string.material_no_text, part.fileName)
        }
        val name = part.fileName.substringAfterLast('/').substringAfterLast('\\')
        if (documents.isNotEmpty()) {
            documents.append("\n\n")
            textBytes += 2
        }
        if (text.length > CompanionEngine.MAX_REQUEST_BYTES) throw MaterialLimit(R.string.collab_status_text_limit, name)
        textBytes += name.toByteArray().size + 1L + text.toByteArray().size
        if (textBytes > CompanionEngine.MAX_REQUEST_BYTES) throw MaterialLimit(R.string.collab_status_text_limit, name)
        documents.append(name).append('\n').append(text)
    }
    CompanionMaterial(documents.toString(), images, sources)
}

private fun materialPart(name: String, mime: String, url: String): UIMessagePart =
    if (mime.startsWith("image/") && mime != "image/svg+xml") UIMessagePart.Image(url)
    else UIMessagePart.Document(url, name, documentMime(name, mime))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MaterialSheet(
    route: CompanionRoute,
    recipient: MaterialRecipient?,
    draft: CompanionMaterialDraft,
    onDismiss: () -> Unit,
    onSent: () -> Unit,
) {
    val context = LocalContext.current
    val files: FilesManager = koinInject()
    val engine: CompanionEngine = koinInject()
    val input = draft.input
    val latestRecipient by rememberUpdatedState(recipient)
    val selected = draft.destination
    val canSend = recipient != null && recipient.key == selected?.key
    val addition = draft.addition
    val adding = addition != null && addition.recipient?.key == selected?.key
    val busy = draft.busy || input.savingSketch || draft.pickingDocuments || adding
    val workspace = workspaceImageContext(
        route.assistant.workspaceId?.toString(), route.conversation.workspaceCwd, route.conversation.workspaceCwdScoped,
    )
    var notes by remember { mutableStateOf(false) }
    var browsing by remember { mutableStateOf(false) }
    var discarding by remember { mutableStateOf(false) }
    val parts = input.messageContent
    var preview by remember(parts) { mutableStateOf<CompanionMaterial?>(null) }
    var previewIssue by remember(parts) { mutableStateOf<String?>(null) }
    LaunchedEffect(parts) {
        try {
            val material = files.prepareMaterial(parts, draft.prepared)
            if (input.messageContent != parts) return@LaunchedEffect
            draft.prepared = material
            preview = material
        } catch (e: CancellationException) {
            throw e
        } catch (limit: MaterialLimit) {
            draft.prepared = null
            previewIssue = limit.describe(context)
        } catch (_: Exception) {
            draft.prepared = null
            previewIssue = context.getString(R.string.collab_unreadable)
        }
    }

    fun attach(load: suspend () -> List<UIMessagePart>) {
        if (draft.busy) return
        draft.busy = true
        draft.problem = null
        draft.scope.launch {
            try {
                val added = withContext(Dispatchers.IO) { load() }
                if (draft.destination?.key == selected?.key && latestRecipient?.key == recipient?.key) {
                    input.messageContent += added
                } else {
                    files.deleteChatFiles(added.localFileUrls().map { it.toUri() })
                    draft.problem = context.getString(R.string.tablet_picker_changed)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (limit: MaterialLimit) {
                draft.problem = limit.describe(context)
            } catch (_: Exception) {
                draft.problem = context.getString(R.string.collab_unreadable)
            } finally {
                draft.busy = false
            }
        }
    }
    val openDocuments = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val request = draft.documentRequest ?: return@rememberLauncherForActivityResult
        draft.documentRequest = null
        if (request.destination != draft.destination?.key || request.recipient != latestRecipient?.key) {
            draft.problem = context.getString(R.string.tablet_picker_changed)
            return@rememberLauncherForActivityResult
        }
        if (uris.isNotEmpty()) attach {
            val images = parts.filterIsInstance<UIMessagePart.Image>()
            var count = images.size
            var total = images.sumOf { it.url.toUri().toFile().length() }
            val names = uris.map { source ->
                val name = files.getFileNameFromUri(source) ?: "file"
                val mime = files.getFileMimeType(source)?.takeUnless { it == "application/octet-stream" }
                    ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                    ?: "application/octet-stream"
                val size = runCatching {
                    context.contentResolver.query(source, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
                    }
                }.getOrNull()?.takeIf { it >= 0 }
                if (size != null) checkSize(name, mime, size)
                if (mime.startsWith("image/") && mime != "image/svg+xml") {
                    total += size ?: 0L
                    if (++count > CompanionEngine.MAX_MATERIAL_IMAGES) throw MaterialLimit(R.string.collab_status_image_count)
                    if (total > CompanionEngine.MAX_MATERIAL_IMAGE_BYTES) throw MaterialLimit(R.string.collab_status_image_limit)
                } else documentMime(name, mime)
                name to mime
            }
            val copied = files.createChatFilesByContents(uris)
            if (copied.size != names.size) {
                files.deleteChatFiles(copied)
                throw MaterialLimit(R.string.material_missing)
            }
            names.mapIndexed { index, (name, mime) -> materialPart(name, mime, copied[index].toString()) }
        }
    }
    fun pickDocuments(mime: String) {
        if (draft.pickingDocuments || draft.busy || input.savingSketch) return
        draft.documentRequest = CompanionMaterialDraft.DocumentRequest(selected?.key, recipient?.key)
        try {
            openDocuments.launch(arrayOf(mime))
        } catch (e: Exception) {
            draft.documentRequest = null
            if (e is CancellationException) throw e
            draft.problem = context.getString(R.string.collab_unreadable)
        }
    }
    LaunchedEffect(draft, addition, adding) {
        if (addition !is CompanionMaterialDraft.PickFiles || !adding) return@LaunchedEffect
        draft.addition = null
        pickDocuments(addition.mime)
    }
    fun dismiss() {
        draft.addition = null
        onDismiss()
    }

    if (discarding) {
        AlertDialog(
            onDismissRequest = { discarding = false },
            title = { Text(stringResource(R.string.material_discard_title)) },
            text = { Text(stringResource(R.string.material_discard_body)) },
            confirmButton = {
                TextButton(onClick = {
                    discarding = false
                    draft.clear(files)
                    onDismiss()
                }) { Text(stringResource(R.string.material_discard), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { discarding = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    ModalBottomSheet(
        onDismissRequest = { if (!busy) dismiss() },
        sheetGesturesEnabled = !busy,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            Modifier.fillMaxWidth().imePadding().padding(horizontal = AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        ) {
            Text(
                if (selected == null) stringResource(R.string.collab_material)
                else stringResource(R.string.collab_send_to, selected.title),
                style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (!canSend) {
                Text(
                    stringResource(if (recipient == null) R.string.material_no_recipient else R.string.material_changed),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                )
                if (recipient != null) TextButton(
                    enabled = !busy,
                    onClick = {
                        if (draft.addition?.recipient?.key != recipient.key) draft.addition = null
                        draft.destination = recipient
                        draft.problem = null
                    },
                ) { Text(stringResource(R.string.material_change_to, recipient.title)) }
            }
            Text(stringResource(R.string.collab_material_hint), style = MaterialTheme.typography.bodySmall)
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
            ) {
                androidx.compose.material3.OutlinedTextField(
                    state = input.textContent,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.collab_paste)) },
                    enabled = !busy,
                    lineLimits = androidx.compose.foundation.text.input.TextFieldLineLimits.MultiLine(3, 7),
                )
                FlowRow {
                    TextButton(enabled = !busy, onClick = { pickDocuments("*/*") }) {
                        Text(stringResource(R.string.collab_local))
                    }
                    TextButton(enabled = !busy, onClick = { pickDocuments("image/*") }) {
                        Text(stringResource(R.string.photo))
                    }
                    TextButton(enabled = !busy && addition == null, onClick = { notes = true }) { Text(stringResource(R.string.notes)) }
                    if (workspace != null) {
                        TextButton(enabled = !busy, onClick = { browsing = true }) { Text(stringResource(R.string.collab_workspace)) }
                    }
                }
                if (parts.isNotEmpty()) MediaFileInputRow(state = input, busy = busy)
                preview?.documents?.takeIf { it.isNotEmpty() }?.let { content ->
                    Text(
                        stringResource(R.string.collab_preview, content.length),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(content.take(800), maxLines = 8, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                }
                OutlinedTextField(
                    draft.instructions, onValueChange = { draft.instructions = it },
                    modifier = Modifier.fillMaxWidth(), enabled = !busy,
                    label = { Text(stringResource(R.string.collab_task)) }, maxLines = 3,
                )
            }
            val error = previewIssue ?: draft.problem
            if (error != null) Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (busy || preview == null && previewIssue == null) CircularProgressIndicator(Modifier.size(18.dp))
                if (draft.hasContent()) TextButton(enabled = !busy, onClick = { discarding = true }) {
                    Text(stringResource(R.string.material_discard), color = MaterialTheme.colorScheme.error)
                }
                TextButton(enabled = !busy, onClick = ::dismiss) { Text(stringResource(R.string.material_close)) }
                Button(
                    enabled = !busy && canSend && preview != null && draft.hasContent(),
                    onClick = {
                        val material = preview ?: return@Button
                        val destination = draft.destination ?: return@Button
                        if (draft.busy || draft.pickingDocuments || input.savingSketch || destination.key != latestRecipient?.key ||
                            input.messageContent != parts
                        ) return@Button
                        val text = material.textWith(draft.instructions, input.textContent.text.toString())
                        draft.busy = true
                        draft.problem = null
                        draft.scope.launch {
                            try {
                                engine.submitMaterial(route.conversation.id, text, material.images, destination.identity)
                                    .onSuccess {
                                        draft.clear(files)
                                        onSent()
                                    }.onFailure { draft.problem = it.message ?: context.getString(R.string.collab_retry_failed) }
                            } finally {
                                draft.busy = false
                            }
                        }
                    },
                ) { Text(stringResource(R.string.send)) }
            }
        }
    }
    if (notes) {
        ModalBottomSheet(
            onDismissRequest = { notes = false },
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
        ) {
            NoteList(repository = koinInject(), onPaste = { paste ->
                if (!notes || !draft.visible || draft.busy || input.savingSketch || draft.pickingDocuments ||
                    draft.destination?.key != selected?.key || latestRecipient?.key != recipient?.key
                ) false else {
                    when (paste) {
                        is NotePaste.Text -> input.appendText(paste.text)
                        is NotePaste.Files -> input.addFiles(paste.documents)
                    }
                    draft.problem = null
                    notes = false
                    true
                }
            })
        }
    }
    if (browsing && workspace != null) {
        MaterialWorkspacePicker(workspace, onDismiss = { browsing = false }) { entry, repository ->
            browsing = false
            attach {
                val extension = entry.name.substringAfterLast('.', "").lowercase()
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
                if (entry.sizeBytes >= 0) checkSize(entry.name, mime, entry.sizeBytes)
                val bytes = repository.readRootfsBytesBounded(
                    workspace.workspaceId, entry.path, CompanionEngine.MAX_MATERIAL_IMAGE_BYTES.toLong(), workspace.filesScope,
                )
                val local = files.createChatFilesByByteArrays(listOf(bytes), entry.name, mime).single()
                listOf(materialPart(entry.name, mime, local.toString()))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MaterialWorkspacePicker(
    workspace: WorkspaceImageContext,
    onDismiss: () -> Unit,
    onPick: (WorkspaceFileEntry, WorkspaceRepository) -> Unit,
) {
    val repository: WorkspaceRepository = koinInject()
    val root = if (workspace.filesScope == null) WorkspaceManager.ROOTFS_WORKSPACE_DIR else workspace.cwd
    var path by remember(workspace) { mutableStateOf(workspace.cwd) }
    var files by remember(path) { mutableStateOf<List<WorkspaceFileEntry>?>(null) }
    var failed by remember(path) { mutableStateOf(false) }
    LaunchedEffect(workspace, path) {
        try {
            files = repository.listRootfs(workspace.workspaceId, path, workspace.filesScope)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Row(Modifier.fillMaxWidth().padding(horizontal = AppSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
            Text(path, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        }
        if (path != root) TextButton(onClick = { path = path.substringBeforeLast('/').ifBlank { root } }) { Text("↑  ..") }
        when {
            failed -> Text(stringResource(R.string.collab_unreadable), Modifier.padding(AppSpacing.sm))
            files == null -> CircularProgressIndicator(Modifier.size(24.dp))
            files.isNullOrEmpty() -> Text(stringResource(R.string.collab_no_files), Modifier.padding(AppSpacing.sm))
        }
        LazyColumn {
            items(files.orEmpty(), key = { it.path }) { entry ->
                Text(
                    entry.name + if (entry.isDirectory) "  ›" else "",
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
                        if (entry.isDirectory) path = entry.path else onPick(entry, repository)
                    }.padding(AppSpacing.sm),
                )
            }
        }
    }
}

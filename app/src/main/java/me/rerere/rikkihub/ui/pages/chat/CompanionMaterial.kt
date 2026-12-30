package me.rerere.rikkihub.ui.pages.chat

import android.content.Context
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
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.effectivePrimaryWorkspaceId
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
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceManager
import org.koin.compose.koinInject

internal class MaterialLimit(@androidx.annotation.StringRes val reason: Int, private val name: String? = null) : Exception() {
    fun describe(context: Context): String =
        listOfNotNull(name?.substringAfterLast('/')?.substringAfterLast('\\')?.take(80), context.getString(reason))
            .joinToString(" · ")
}

@kotlinx.serialization.Serializable
internal data class MaterialRecipient(val identity: String, val key: String, val title: String, val acceptsImages: Boolean = true, val branch: String? = null)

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
    var skipped by mutableStateOf(emptyList<String>())
    var prepared: CompanionMaterial? = null
    var addition by mutableStateOf<Addition?>(null)
    class DocumentRequest(val destination: String?, val recipient: String?, val replacement: UIMessagePart? = null)
    var documentRequest by mutableStateOf<DocumentRequest?>(null)
    val pickingDocuments get() = documentRequest != null

    fun hasContent() = !input.isEmpty() || instructions.isNotBlank() || skipped.isNotEmpty()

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
        skipped = emptyList()
        prepared = null
        addition = null
        if (urls.isNotEmpty()) scope.launch(Dispatchers.IO) { files.deleteChatFiles(urls.map { it.toUri() }) }
    }
}

internal data class CompanionMaterial(
    val documents: String,
    val images: List<UIMessagePart.Image>,
    val sources: List<Triple<UIMessagePart, Long, Long>>,
    val rejected: List<Pair<UIMessagePart, MaterialLimit>> = emptyList(),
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
    return formattedDocuments[extension] ?: mime
}

internal suspend fun FilesManager.prepareMaterial(
    parts: List<UIMessagePart>,
    cached: CompanionMaterial? = null,
    acceptsImages: Boolean = true,
    allowPartial: Boolean = false,
): CompanionMaterial = withContext(Dispatchers.IO) {
    val root = uploadDir().canonicalFile
    val images = mutableListOf<UIMessagePart.Image>()
    val sources = mutableListOf<Triple<UIMessagePart, Long, Long>>()
    val rejected = mutableListOf<Pair<UIMessagePart, MaterialLimit>>()
    val documents = StringBuilder()
    for (part in parts) {
        currentCoroutineContext().ensureActive()
        try {
            val url = when (part) {
                is UIMessagePart.Document -> part.url
                is UIMessagePart.Image -> part.url
                else -> throw MaterialLimit(R.string.material_unsupported)
            }
            val location = (part.metadata?.get("workspaceMaterial") as? JsonPrimitive)?.content
            val name = location ?: (part as? UIMessagePart.Document)?.fileName ?: url.substringAfterLast('/')
            val file = runCatching { url.toUri().toFile().canonicalFile }.getOrNull()
            if (file == null || file.parentFile != root || !file.isFile) {
                throw MaterialLimit(R.string.material_missing, name)
            }
            if (file.length() == 0L) throw MaterialLimit(R.string.material_empty, name)
            if (part is UIMessagePart.Image) {
                if (!acceptsImages) throw MaterialLimit(R.string.collab_status_image_unsupported, name)
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(file.path, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw MaterialLimit(R.string.collab_status_image_read, name)
                images += part
            } else if (part is UIMessagePart.Document) {
                val text = DocumentAsPromptTransformer.readDocumentContent(
                    part.copy(mime = documentMime(name, part.mime)),
                    onUnavailable = { throw MaterialLimit(R.string.material_no_text, name) },
                )
                if (text.isBlank()) throw MaterialLimit(R.string.material_no_text, name)
                if (documents.isNotEmpty()) documents.append("\n\n")
                documents.append(location ?: name.substringAfterLast('/').substringAfterLast('\\')).append('\n').append(text)
            }
            sources += Triple(part, file.length(), file.lastModified())
        } catch (failure: MaterialLimit) {
            if (!allowPartial) throw failure
            rejected += part to failure
        }
    }
    if (rejected.isEmpty() && cached?.rejected?.isEmpty() == true && cached.sources == sources) return@withContext cached
    CompanionMaterial(documents.toString(), images, sources, rejected)
}

private fun materialPart(name: String, mime: String, url: String): UIMessagePart =
    if (mime.startsWith("image/") && mime != "image/svg+xml") UIMessagePart.Image(url)
    else UIMessagePart.Document(url, name, mime)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
internal fun MaterialSheet(
    route: CompanionRoute,
    recipient: MaterialRecipient?,
    draft: CompanionMaterialDraft,
    saveDraft: suspend () -> Unit,
    onDismiss: () -> Unit,
    onSent: () -> Unit,
) {
    val context = LocalContext.current
    val files: FilesManager = koinInject()
    val engine: CompanionEngine = koinInject()
    val input = draft.input
    val latestRecipient by rememberUpdatedState(recipient)
    val selected = draft.destination
    val canSend = recipient != null && recipient.key == selected?.key && selected.branch?.let(route::acceptsDestination) != false
    val addition = draft.addition
    val adding = addition != null && addition.recipient?.key == selected?.key
    val busy = draft.busy || input.savingSketch || draft.pickingDocuments || adding
    val workspace = workspaceImageContext(
        route.conversation.effectivePrimaryWorkspaceId(route.settings)?.toString(),
        route.conversation.workspaceCwd,
        route.conversation.workspaceCwdScoped,
    )
    var notes by remember { mutableStateOf(false) }
    var browsing by remember { mutableStateOf(false) }
    var discarding by remember { mutableStateOf(false) }
    val parts = input.messageContent
    var preview by remember(parts) { mutableStateOf<CompanionMaterial?>(null) }
    var previewIssue by remember(parts) { mutableStateOf<String?>(null) }
    LaunchedEffect(parts, recipient?.acceptsImages) {
        try {
            val material = files.prepareMaterial(parts, draft.prepared, recipient?.acceptsImages != false, allowPartial = true)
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

    fun <T> attach(items: List<T>, name: (T) -> String, replacing: UIMessagePart? = null, load: suspend (T) -> UIMessagePart) {
        if (draft.busy) return
        draft.busy = true
        draft.problem = null
        draft.scope.launch {
            try {
                val missed = mutableListOf<String>()
                val added = withContext(Dispatchers.IO) {
                    items.mapNotNull { source ->
                        try {
                            load(source)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            missed += (failure as? MaterialLimit)?.describe(context)
                                ?: (name(source) + " · " + context.getString(R.string.material_missing))
                            null
                        }
                    }
                }
                if (draft.destination?.key == selected?.key && latestRecipient?.key == recipient?.key) {
                    val position = input.messageContent.indexOfFirst { it === replacing }
                    if (position >= 0 && added.isNotEmpty()) {
                        input.messageContent = input.messageContent.toMutableList().apply {
                            removeAt(position)
                            addAll(position, added)
                        }
                    } else input.messageContent += added
                    draft.skipped += missed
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
        if (uris.isNotEmpty()) attach(uris, { it.lastPathSegment.orEmpty() }, request.replacement) { source ->
            val name = files.getFileNameFromUri(source) ?: "file"
            val mime = files.getFileMimeType(source)?.takeUnless { it == "application/octet-stream" }
                ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"
            val copied = files.createChatFilesByContents(listOf(source)).singleOrNull()
                ?: throw MaterialLimit(R.string.material_missing, name)
            materialPart(name, mime, copied.toString())
        }
    }
    fun pickDocuments(mime: String, replacing: UIMessagePart? = null) {
        if (draft.pickingDocuments || draft.busy || input.savingSketch) return
        draft.documentRequest = CompanionMaterialDraft.DocumentRequest(selected?.key, recipient?.key, replacing)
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
        onDismissRequest = ::dismiss,
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        sheetGesturesEnabled = true,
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
                else stringResource(R.string.collab_send_to, if (canSend) recipient!!.title else selected.title),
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
                preview?.rejected?.forEach { (bad, issue) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(issue.describe(context), Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                        TextButton(enabled = !busy, onClick = {
                            pickDocuments(if (bad is UIMessagePart.Image) "image/*" else "*/*", bad)
                        }) { Text(stringResource(R.string.material_reselect)) }
                        TextButton(enabled = !busy, onClick = {
                            input.messageContent = input.messageContent - bad
                        }) { Text(stringResource(R.string.material_remove)) }
                    }
                }
                draft.skipped.forEach { issue ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(issue, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { draft.skipped -= issue }) { Text(stringResource(R.string.material_remove)) }
                    }
                }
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
                TextButton(onClick = ::dismiss) { Text(stringResource(R.string.material_close)) }
                val partial = preview?.rejected?.isNotEmpty() == true || draft.skipped.isNotEmpty()
                Button(
                    modifier = Modifier.testTag(if (partial) "material_send_valid" else "material_send"),
                    enabled = !busy && canSend && preview != null && (preview?.sources?.isNotEmpty() == true || draft.instructions.isNotBlank() || input.textContent.text.isNotBlank()),
                    onClick = {
                        val material = preview ?: return@Button
                        val destination = draft.destination ?: return@Button
                        val recipientAtSend = latestRecipient ?: return@Button
                        if (draft.busy || draft.pickingDocuments || input.savingSketch || destination.key != recipientAtSend.key ||
                            input.messageContent != parts
                        ) return@Button
                        val text = material.textWith(draft.instructions, input.textContent.text.toString())
                        val submission = input.materialSubmission("${destination.key}:$text:${material.images.map { it.url }}")
                        draft.busy = true
                        draft.problem = null
                        draft.scope.launch {
                            try {
                                saveDraft()
                                engine.submitMaterial(route.conversation.id, text, material.images, recipientAtSend.identity, submission, route.pathFingerprint)
                                    .onSuccess {
                                        input.receivedMaterial(submission)
                                        if (material.rejected.isEmpty() && draft.skipped.isEmpty()) {
                                            draft.clear(files)
                                            onSent()
                                        } else {
                                            input.messageContent = material.rejected.map { it.first }
                                            input.setMessageText("")
                                            draft.instructions = ""
                                            draft.problem = context.getString(R.string.collab_sent, destination.title)
                                            files.deleteChatFiles(material.sources.map { it.first }.localFileUrls().map { it.toUri() })
                                        }
                                        saveDraft()
                                    }.onFailure { draft.problem = it.message ?: context.getString(R.string.collab_retry_failed) }
                            } finally {
                                draft.busy = false
                            }
                        }
                    },
                ) { Text(stringResource(if (partial) R.string.material_send_valid else R.string.send)) }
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
        MaterialWorkspacePicker(workspace, onDismiss = { browsing = false }) { selectedFiles, repository ->
            browsing = false
            attach(selectedFiles, { it.path }) { entry ->
                val extension = entry.name.substringAfterLast('.', "").lowercase()
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
                val stored = files.saveManagedUpload(entry.name, mime) { out ->
                    repository.exportRootfsFile(workspace.workspaceId, entry.path, out, workspace.filesScope)
                }
                val local = checkNotNull(files.resolveUploadFile(stored)).toUri()
                val location = entry.path.removePrefix("${WorkspaceManager.ROOTFS_WORKSPACE_DIR}/")
                val origin = buildJsonObject { put("workspaceMaterial", location) }
                if (mime.startsWith("image/") && mime != "image/svg+xml") UIMessagePart.Image(local.toString(), origin)
                else UIMessagePart.Document(local.toString(), location, mime, origin)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MaterialWorkspacePicker(
    workspace: WorkspaceImageContext,
    onDismiss: () -> Unit,
    onPick: (List<WorkspaceFileEntry>, WorkspaceRepository) -> Unit,
) {
    val repository: WorkspaceRepository = koinInject()
    val sandboxService: me.rerere.rikkihub.data.workspace.WorkspaceSandboxService = koinInject()
    val root = if (workspace.filesScope == null) WorkspaceManager.ROOTFS_WORKSPACE_DIR else workspace.cwd
    var selected by remember(workspace) { mutableStateOf<Map<String, WorkspaceFileEntry>>(emptyMap()) }
    var path by rememberSaveable(workspace) { mutableStateOf(workspace.cwd) }
    val folders = rememberSaveableStateHolder()
    var reload by remember { mutableStateOf(0) }
    var wakeSandbox by remember(workspace) { mutableStateOf(false) }
    var sandboxPaused by remember(workspace, path, reload, wakeSandbox) { mutableStateOf(false) }
    var files by remember(workspace, path, reload, wakeSandbox) { mutableStateOf<List<WorkspaceFileEntry>?>(null) }
    var failed by remember(workspace, path, reload, wakeSandbox) { mutableStateOf(false) }
    LaunchedEffect(workspace, path, reload, wakeSandbox) {
        try {
            val entity = repository.getById(workspace.workspaceId)
            if (entity?.isSandbox == true && !wakeSandbox) {
                val snap = sandboxService.getStatus(workspace.workspaceId, refreshRemote = true)
                when {
                    snap == null || snap.needsConfiguration || snap.status == me.rerere.workspace.sandbox.SandboxStatus.LOST -> {
                        failed = true
                        return@LaunchedEffect
                    }
                    snap.config.sandboxId.isNullOrBlank() || snap.status == me.rerere.workspace.sandbox.SandboxStatus.NONE -> {
                        files = emptyList()
                        return@LaunchedEffect
                    }
                    snap.status == me.rerere.workspace.sandbox.SandboxStatus.PAUSED -> {
                        sandboxPaused = true
                        return@LaunchedEffect
                    }
                }
            }
            files = repository.listRootfs(workspace.workspaceId, path, workspace.filesScope)
        } catch (e: CancellationException) {
            throw e
        } catch (_: me.rerere.workspace.sandbox.SandboxPausedException) {
            sandboxPaused = true
        } catch (_: Exception) {
            failed = true
        }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = AppSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
            if (path != root) TextButton(onClick = { path = path.substringBeforeLast('/').ifBlank { root } }) { Text("↑  ..") }
            Text(path, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        folders.SaveableStateProvider(path) {
            var filter by rememberSaveable { mutableStateOf("") }
            OutlinedTextField(
                value = filter, onValueChange = { filter = it }, singleLine = true,
                label = { Text(stringResource(R.string.file_manager_search)) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = AppSpacing.sm),
            )
            val visible = remember(files, filter) { files.orEmpty().filter { it.name.contains(filter, ignoreCase = true) } }
            when {
                sandboxPaused -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.workspace_sandbox_paused_files_notice), Modifier.weight(1f).padding(AppSpacing.sm))
                    TextButton(onClick = { wakeSandbox = true }) { Text(stringResource(R.string.workspace_sandbox_paused_wake_action)) }
                }
                failed -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.collab_unreadable), Modifier.weight(1f).padding(AppSpacing.sm))
                    TextButton(onClick = { reload++ }) { Text(stringResource(R.string.collab_retry)) }
                }
                files == null -> CircularProgressIndicator(Modifier.size(24.dp))
                visible.isEmpty() -> Text(stringResource(R.string.collab_no_files), Modifier.padding(AppSpacing.sm))
                else -> androidx.compose.runtime.key(filter) {
                    LazyColumn(Modifier.weight(1f, fill = false), state = rememberLazyListState()) {
                        items(visible, key = { it.path }) { entry ->
                            Text(
                                (if (entry.path in selected) "✓  " else "") + entry.name + if (entry.isDirectory) "  ›" else "",
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
                                    if (entry.isDirectory) path = entry.path
                                    else selected = if (entry.path in selected) selected - entry.path else selected + (entry.path to entry)
                                }.padding(AppSpacing.sm),
                            )
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().imePadding().padding(AppSpacing.sm), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            Button(enabled = selected.isNotEmpty(), onClick = { onPick(selected.values.toList(), repository) }) {
                Text(stringResource(R.string.material_add_count, selected.size))
            }
        }
    }
}

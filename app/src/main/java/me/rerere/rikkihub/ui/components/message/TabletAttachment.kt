package me.rerere.rikkihub.ui.components.message

import android.content.Context
import android.content.Intent
import android.os.FileObserver
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isTemporaryImagePreview
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.entity.ManagedFileEntity
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.management.common.canonicalDigestOf
import me.rerere.rikkihub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkihub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkihub.ui.components.ui.LocalExportContext
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.*
import me.rerere.rikkihub.ui.pages.extensions.workspace.isReadableName
import me.rerere.rikkihub.ui.pages.extensions.workspace.workspaceQuote
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.TitleGlyph
import me.rerere.rikkihub.data.db.entity.decodeStoredMessages
import org.koin.compose.koinInject
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.MessageDigest
import kotlin.uuid.Uuid
import me.rerere.rikkihub.ui.theme.ReadingSurface
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.ui.pages.extensions.workspace.rememberReadingSelection
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import me.rerere.rikkihub.ui.pages.extensions.workspace.readingFieldSelectionColors

private const val MAX_TEXT_BYTES = 8L * 1024 * 1024

// Never resolve a message URL against the filesystem. Only a direct child of this app's
// upload root may be looked up, and only the managed row may supply the actual File.
internal fun uploadName(root: File, url: String): String? {
    val uri = url.toUri()
    if (uri.scheme != "file" || !uri.authority.isNullOrEmpty() || uri.query != null || uri.fragment != null) return null
    val name = uri.lastPathSegment ?: return null
    if (name.contains('/') || name.contains("..") || name == "." || '\u0000' in name) return null
    return name.takeIf { uri.path == "${root.absolutePath}/$name" }
}

private fun UIMessagePart.previewUrl(image: Boolean): String? = when (this) {
    is UIMessagePart.Image -> url.takeIf { image }
    is UIMessagePart.Document -> url.takeIf {
        !image && (isReadableName(fileName) || mime.substringBefore(';').lowercase() in
            setOf("text/plain", "text/markdown", "text/x-markdown"))
    }
    else -> null
}

internal fun openMessageDocument(context: Context, url: String) {
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", url.toUri().toFile())
        val view = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(view, null))
    }.onFailure {
        android.widget.Toast.makeText(context, R.string.file_manager_open_failed, android.widget.Toast.LENGTH_SHORT).show()
    }
}

internal fun canOpenTabletAttachment(
    loading: Boolean,
    part: UIMessagePart,
): Boolean {
    if (loading) return false
    if (part is UIMessagePart.Image && part.isTemporaryImagePreview()) return false
    return true
}

@Composable
internal fun tabletAttachmentAction(
    chat: Uuid?,
    assistant: Uuid?,
    message: Uuid?,
    index: Int,
    part: UIMessagePart,
    loading: Boolean = false,
): (() -> Unit)? {
    if (!canOpenTabletAttachment(loading, part)) return null
    val tablet = LocalTablet.current ?: return null
    if (!tablet.enabled || LocalExportContext.current || chat == null || assistant == null || message == null ||
        tablet.activeChatId != chat
    ) return null
    val image = part is UIMessagePart.Image
    val url = part.previewUrl(image) ?: return null
    if (!url.startsWith("file:")) return null
    val files = koinInject<FilesManager>()
    val name = uploadName(files.uploadDir(), url) ?: return null
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var original by remember(url) { mutableStateOf(false) }
    if (original) ImagePreviewDialog(images = listOf(url)) { original = false }
    return {
        val page = tablet.page
        scope.launch {
            val entity = try {
                files.getByRelativePath("${FileFolders.UPLOAD}/$name")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                tablet.message(R.string.tablet_missing)
                return@launch
            }
            if (!tablet.chatVisible || tablet.activeChatId != chat || message !in tablet.messagePath || page != tablet.page) {
                return@launch
            }
            if (entity == null || !image && entity.sizeBytes > MAX_TEXT_BYTES) {
                if (image) original = true else openMessageDocument(context, url)
            } else {
                tablet.open(MaterialPage.Attachment(
                    chat.toString(), assistant.toString(), message.toString(), index, entity.id, image,
                ))
            }
        }
    }
}

private data class AttachmentSource(
    val nodeId: String,
    val conversation: String,
    val generation: Long,
    val entity: ManagedFileEntity,
    val file: File,
)

private data class AttachmentSnapshot(val origin: AttachmentSource, val source: String, val text: String?)

private suspend fun MaterialPage.Attachment.resolve(
    database: AppDatabase,
    files: FilesManager,
    nodeId: String?,
): AttachmentSource? = withContext(Dispatchers.IO) {
    try {
        val (entity, file) = files.resolveUploadEntity(fileId) ?: return@withContext null
        if (!file.isFile || Files.isSymbolicLink(files.uploadDir().toPath()) ||
            file.parentFile != files.uploadDir().canonicalFile
        ) return@withContext null
        database.withTransaction {
            val chatRow = database.conversationDao().getLightConversationsByIds(listOf(chat)).singleOrNull()
            if (chatRow?.assistantId != assistant) return@withTransaction null
            val dao = database.messageNodeDao()
            val rows = if (nodeId == null) dao.findNodesContaining(chat, message)
                else listOfNotNull(dao.getNodeById(chat, nodeId))
            val node = rows.firstOrNull { row ->
                val current = decodeStoredMessages(row.messages).getOrNull(row.selectIndex)
                if (current?.id?.toString() != message) return@firstOrNull false
                val url = current.parts.getOrNull(index)?.previewUrl(image) ?: return@firstOrNull false
                uploadName(files.uploadDir(), url) == file.name
            } ?: return@withTransaction null
            AttachmentSource(node.id, chatRow.title, chatRow.generation, entity, file)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

private suspend fun MaterialPage.Attachment.readSnapshot(
    origin: AttachmentSource,
    expected: String?,
): AttachmentSnapshot? = withContext(Dispatchers.IO) {
    try {
        val path = origin.file.toPath()
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attributes.isRegularFile || !image && attributes.size() > MAX_TEXT_BYTES) return@withContext null
        val digest = MessageDigest.getInstance("SHA-256")
        val text = DataInputStream(DigestInputStream(Files.newInputStream(path, NOFOLLOW_LINKS), digest)).use { input ->
            if (image) {
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (input.read(buffer) != -1) currentCoroutineContext().ensureActive()
                null
            } else {
                val bytes = ByteArray(attributes.size().toInt())
                input.readFully(bytes)
                if (input.read() != -1) return@withContext null
                try {
                    bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF").takeUnless { '\u0000' in it }
                } catch (_: java.nio.charset.CharacterCodingException) {
                    null
                }
            }
        }
        val after = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!after.isRegularFile || after.fileKey() != attributes.fileKey() ||
            after.lastModifiedTime() != attributes.lastModifiedTime() || after.size() != attributes.size()
        ) return@withContext null
        val source = canonicalDigestOf(listOf(
            chat, assistant, message, origin.nodeId, index.toString(), image.toString(), origin.generation.toString(),
            fileId.toString(), origin.entity.relativePath, origin.entity.createdAt.toString(), attributes.fileKey().toString(),
            attributes.creationTime().toString(), digest.digest().toHexString(),
        ))
        if (expected != null && source != expected) return@withContext null
        AttachmentSnapshot(origin, source, text)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

@Composable
internal fun TabletAttachment(
    tablet: TabletState,
    item: MaterialPage.Attachment,
    expectedSource: String?,
    onSource: (String?) -> Unit,
    retry: () -> Unit,
) {
    val database = koinInject<AppDatabase>()
    val files = koinInject<FilesManager>()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val assistant = LocalSettings.current.assistants.firstOrNull { it.id.toString() == item.assistant }
    val sameBranch = tablet.activeChatId.toString() != item.chat || tablet.messagePath.any { it.toString() == item.message }
    var loaded by remember(item) { mutableStateOf<AttachmentSnapshot?>(null) }
    var original by remember(item) { mutableStateOf(expectedSource) }
    var failed by remember(item) { mutableStateOf(false) }
    var revision by remember(item) { mutableIntStateOf(0) }
    var viewer by remember(item) { mutableStateOf(false) }
    LifecycleResumeEffect(item) {
        revision++
        onPauseOrDispose { }
    }
    LaunchedEffect(item, assistant?.id, sameBranch, revision, tablet.rightVisible, expectedSource) {
        if (!tablet.rightVisible) return@LaunchedEffect
        if (assistant == null || !sameBranch) {
            failed = true
            loaded = null
            onSource(null)
            return@LaunchedEffect
        }
        // Selecting another reply can change just message_node.select_index. Watching the
        // conversation timestamp alone would leave a pinned attachment on the old branch.
        database.invalidationTracker.createFlow("conversationentity", "message_node", "managed_files")
            .map { item.resolve(database, files, loaded?.origin?.nodeId) }
            .distinctUntilChanged()
            .collect { origin ->
                val current = origin?.let { item.readSnapshot(it, expectedSource ?: original) }
                loaded = current
                if (current != null) original = current.source else viewer = false
                failed = current == null
                onSource(current?.source.takeIf { item.image || current?.text != null })
            }
    }
    val preview = loaded
    if (failed) return Unavailable(retry)
    if (preview == null) return CircularProgressIndicator()
    DisposableEffect(preview.origin.file) {
        @Suppress("DEPRECATION")
        val observer = object : FileObserver(preview.origin.file.absolutePath, DELETE_SELF or MOVE_SELF or CLOSE_WRITE) {
            override fun onEvent(event: Int, path: String?) { scope.launch { revision++ } }
        }
        observer.startWatching()
        onDispose { observer.stopWatching() }
    }
    suspend fun stillAvailable(): Boolean {
        val origin = item.resolve(database, files, preview.origin.nodeId) ?: return false
        return item.readSnapshot(origin, preview.source) != null && tablet.rightVisible && tablet.page == item &&
            loaded?.source == preview.source && !tablet.leaving
    }
    fun useFile(action: () -> Unit) {
        scope.launch {
            if (stillAvailable()) {
                action()
            } else {
                onSource(null)
                failed = true
                toaster.show(context.getString(R.string.tablet_missing), type = ToastType.Error)
            }
        }
    }
    val uri = preview.origin.file.toUri().toString()
    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding().padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(preview.origin.entity.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                Text(
                    listOfNotNull(assistant?.name, preview.origin.conversation).filter(String::isNotBlank).joinToString(" · "),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall,
                )
            }
            if (item.image) {
                IconButton(onClick = { useFile { viewer = true } }) { TitleGlyph(Glyphs.Fullscreen) }
            } else {
                TextButton(onClick = { useFile { openMessageDocument(context, uri) } }) {
                    Text(stringResource(R.string.file_manager_open_with))
                }
            }
        }
        if (item.image) {
            ZoomableAsyncImage(
                model = uri, contentDescription = preview.origin.entity.displayName, modifier = Modifier.fillMaxSize(),
                memoryCacheKey = preview.source, onClick = { useFile { viewer = true } },
            )
            if (viewer && tablet.rightVisible) {
                ImagePreviewDialog(images = listOf(uri), validateSave = { viewer && stillAvailable() }) { viewer = false }
            }
        } else if (preview.text != null) {
            val state = remember(preview.source) { TextFieldState(preview.text) }
            val quote = tablet.boundQuote()
            val checkedQuote = remember(quote, preview.source) {
                { text: String -> useFile { quote(text) } }
            }
            ReadingSurface(ReadingScene.PREVIEW, Modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalTextSelectionColors provides readingFieldSelectionColors()) {
                    BasicTextField(
                        state = state, readOnly = true,
                        outputTransformation = rememberReadingSelection(),
                        modifier = Modifier.fillMaxSize().workspaceQuote(state, checkedQuote).testTag("tablet_attachment_text"),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    )
                }
            }
        } else Text(stringResource(R.string.workspace_editor_unavailable))
    }
}

package me.rerere.rikkihub.ui.components.message

import android.content.Context
import android.content.Intent
import android.view.GestureDetector
import android.view.MotionEvent
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CardDefaults
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import me.rerere.rikkihub.ui.components.ui.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import me.rerere.rikkihub.ui.pages.extensions.workspace.workspaceQuote
import androidx.compose.ui.input.pointer.motionEventSpy
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.size.Precision
import com.jvziyaoyao.scale.image.pager.ImagePager
import com.jvziyaoyao.scale.zoomable.pager.rememberZoomablePagerState
import java.io.File
import java.io.FileNotFoundException
import java.io.OutputStream
import java.nio.file.NoSuchFileException
import java.util.Locale
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Share08
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.hasUnavailableOutcome
import me.rerere.rikkihub.data.ai.tools.issuedWorkspaceIdentity
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.workspace.WorkspaceFileReadLimitExceededException
import me.rerere.workspace.WorkspaceFilesScope
import me.rerere.workspace.WorkspaceManager
import org.koin.compose.koinInject
import me.rerere.rikkihub.ui.theme.ReadingSurface
import me.rerere.rikkihub.ui.theme.ReadingPanel
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.ui.pages.extensions.workspace.rememberReadingSelection
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.TextLayoutResult
import me.rerere.rikkihub.ui.pages.extensions.workspace.readingSample
import androidx.compose.ui.unit.IntSize
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.runtime.CompositionLocalProvider
import me.rerere.rikkihub.ui.pages.extensions.workspace.readingFieldSelectionColors

private const val DEFAULT_VISIBLE_COUNT = 3
private val WORKSPACE_FILE_TOOL_NAMES = setOf(
    "workspace_write_file",
    "workspace_edit_file",
    "str_replace_editor",
)
private val DENIED_ACP_KINDS = setOf(
    "delete",
    "read",
    "search",
    "fetch",
    "think",
    "plan",
    "execute",
)
private val ACP_MUTATION_TOOL_NAMES = setOf(
    "write",
    "write_file",
    "write_to_file",
    "create_file",
    "save_file",
    "edit",
    "edit_file",
    "multi_edit",
    "multiedit",
    "notebook_edit",
    "notebookedit",
    "replace_file_content",
    "multi_replace_file_content",
    "str_replace",
    "str_replace_editor",
    "patch",
    "apply_patch",
    "apply_diff",
    "update_file",
    "modify_file",
    "insert_text",
    "move",
    "move_file",
    "rename",
    "rename_file",
    "workspace_write_file",
    "workspace_edit_file",
)
private val ACP_MOVE_TARGET_KEYS = listOf(
    "destination",
    "Destination",
    "target_file",
    "TargetFile",
    "to",
    "new_path",
    "newPath",
    "dest",
    "dest_path",
    "destPath",
    "target",
    "targetPath",
    "target_path",
)
private val ACP_FALLBACK_INPUT_KEYS = listOf(
    "path",
    "file_path",
    "filePath",
    "target_file",
    "TargetFile",
    "destination",
    "Destination",
    "AbsolutePath",
)
private val URI_SCHEME_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

private data class EditedFileEntry(
    val path: String,
    val workspaceId: String? = null,
)

private fun extractEditedFileEntries(
    parts: List<UIMessagePart>,
    workspaceCwd: String? = null,
    workspaceCwdScoped: Boolean = false,
): List<EditedFileEntry> = parts
    .filterIsInstance<UIMessagePart.Tool>()
    .flatMap { tool ->
        when {
            tool.toolName in WORKSPACE_FILE_TOOL_NAMES -> listOfNotNull(
                extractWorkspaceToolPath(tool)?.let { path ->
                    EditedFileEntry(path = path, workspaceId = tool.issuedWorkspaceIdentity?.workspaceId)
                }
            )
            AcpParts.isAcpTool(tool) -> extractAcpEditedFilePaths(tool, workspaceCwd, workspaceCwdScoped)
                .map { EditedFileEntry(path = it, workspaceId = null) }
            else -> emptyList()
        }
    }
    .distinct()

internal fun extractEditedFilePaths(
    parts: List<UIMessagePart>,
    workspaceCwd: String? = null,
    workspaceCwdScoped: Boolean = false,
): List<String> = extractEditedFileEntries(parts, workspaceCwd, workspaceCwdScoped)
    .map { it.path }
    .distinct()

private fun extractWorkspaceToolPath(tool: UIMessagePart.Tool): String? {
    // 被中断/被关闭、从未执行的调用（unavailable）没写过文件
    if (!tool.isExecuted || tool.hasUnavailableOutcome(Json)) return null
    val input = tool.inputAsJson() as? JsonObject ?: return null
    if (tool.toolName == "str_replace_editor") {
        val command = input.stringOrNull("command")
        if (command != "create" && command != "str_replace" && command != "insert") {
            return null
        }
    }
    return input.stringOrNull("path")
}

private fun extractAcpEditedFilePaths(
    tool: UIMessagePart.Tool,
    workspaceCwd: String?,
    workspaceCwdScoped: Boolean,
): List<String> {
    if (AcpParts.isLocalCommand(tool)) return emptyList()
    if (!tool.isExecuted || tool.approvalState is ToolApprovalState.Denied) return emptyList()
    if (AcpParts.status(tool) != "completed") return emptyList()
    if (tool.toolName == AcpParts.ASK_QUESTION) return emptyList()

    val acp = tool.metadata?.get(AcpParts.META_KEY) as? JsonObject ?: return emptyList()
    val kind = acp.stringOrNull("kind")?.lowercase()
    if (kind in DENIED_ACP_KINDS) return emptyList()

    val diffPaths = (acp["content"] as? JsonArray).orEmpty().mapNotNull { item ->
        val obj = item as? JsonObject ?: return@mapNotNull null
        if (obj.stringOrNull("type") != "diff") return@mapNotNull null
        obj.stringOrNull("path")?.takeIf { it.isNotBlank() }
    }
    val inputObj = tool.inputAsJson() as? JsonObject
    val acpRawInput = acp["rawInput"] as? JsonObject
    val strippedName = tool.toolName.removePrefix(AcpParts.TOOL_PREFIX).lowercase()

    val allowed = when (kind) {
        "edit", "move" -> true
        null, "other" -> {
            val strReplaceOk = strippedName != "str_replace_editor" ||
                inputObj?.stringOrNull("command") != "view"
            diffPaths.isNotEmpty() || (strippedName in ACP_MUTATION_TOOL_NAMES && strReplaceOk)
        }
        else -> false
    }
    if (!allowed) return emptyList()

    val candidates = when {
        diffPaths.isNotEmpty() -> diffPaths
        kind == "move" -> extractAcpMoveCandidates(acp, inputObj, acpRawInput)
        else -> {
            val locationPaths = extractAcpLocationPaths(acp)
            if (locationPaths.isNotEmpty()) {
                locationPaths
            } else {
                listOfNotNull(firstInputPath(inputObj, acpRawInput, ACP_FALLBACK_INPUT_KEYS))
            }
        }
    }

    return candidates.mapNotNull { raw ->
        resolvePreviewableAcpPath(raw, workspaceCwd, workspaceCwdScoped)
    }
}

private fun extractAcpMoveCandidates(
    acp: JsonObject,
    inputObj: JsonObject?,
    acpRawInput: JsonObject?,
): List<String> {
    firstInputPath(inputObj, acpRawInput, ACP_MOVE_TARGET_KEYS)?.let { return listOf(it) }
    extractAcpLocationPaths(acp).lastOrNull()?.let { return listOf(it) }
    val remainingKeys = ACP_FALLBACK_INPUT_KEYS.filterNot { it in ACP_MOVE_TARGET_KEYS }
    return listOfNotNull(firstInputPath(inputObj, acpRawInput, remainingKeys))
}

private fun extractAcpLocationPaths(acp: JsonObject): List<String> =
    (acp["locations"] as? JsonArray).orEmpty().mapNotNull { item ->
        (item as? JsonObject)?.stringOrNull("path")?.takeIf { it.isNotBlank() }
    }

private fun firstInputPath(
    primary: JsonObject?,
    secondary: JsonObject?,
    keys: List<String>,
): String? {
    for (key in keys) {
        primary?.stringOrNull(key)?.takeIf { it.isNotBlank() }?.let { return it }
    }
    for (key in keys) {
        secondary?.stringOrNull(key)?.takeIf { it.isNotBlank() }?.let { return it }
    }
    return null
}

private fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

internal fun resolvePreviewableAcpPath(
    raw: String,
    workspaceCwd: String?,
    workspaceCwdScoped: Boolean,
): String? {
    val scopeDir = try {
        WorkspaceFilesScope.normalize(workspaceCwd)
    } catch (_: IllegalArgumentException) {
        return null
    }
    if ('\u0000' in raw || '\\' in raw) return null
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.endsWith('/') || trimmed.startsWith("//") || trimmed == "." || trimmed.endsWith("/.")) {
        return null
    }
    if (URI_SCHEME_REGEX.containsMatchIn(trimmed)) return null

    val effectiveCwd = scopeDir?.let(WorkspaceFilesScope::guestPath) ?: WorkspaceManager.ROOTFS_WORKSPACE_DIR
    val combined = if (trimmed.startsWith('/')) trimmed else "$effectiveCwd/$trimmed"
    val rawSegments = combined.split('/')
    if (rawSegments.any { it == ".." }) return null

    val segments = rawSegments.filter { it.isNotEmpty() && it != "." }
    if (segments.isEmpty()) return null
    val normalized = "/" + segments.joinToString("/")

    val workspacePrefix = "${WorkspaceManager.ROOTFS_WORKSPACE_DIR}/"
    if (!normalized.startsWith(workspacePrefix)) return null

    if (workspaceCwdScoped && scopeDir != null) {
        val relative = normalized.removePrefix(workspacePrefix)
        if (!WorkspaceFilesScope.contains(scopeDir, relative)) return null
    }
    return normalized
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EditedFilesList(
    parts: List<UIMessagePart>,
    assistant: Assistant?,
    onPreviewFile: ((String) -> Unit)? = null,
    onPreviewFileRequest: ((WorkspacePreviewRequest) -> Unit)? = null,
    workspaceId: String? = assistant?.workspaceId?.toString(),
    boundWorkspaceIds: List<String> = listOfNotNull(workspaceId),
    workspaceCwd: String? = null,
    workspaceCwdScoped: Boolean = false,
) {
    val boundSet = remember(boundWorkspaceIds, workspaceId) {
        (boundWorkspaceIds + listOfNotNull(workspaceId)).toSet()
    }
    if (boundSet.isEmpty()) return
    val editedFiles = remember(parts, workspaceCwd, workspaceCwdScoped, boundSet, workspaceId) {
        extractEditedFileEntries(
            parts = parts,
            workspaceCwd = workspaceCwd,
            workspaceCwdScoped = workspaceCwdScoped,
        ).mapNotNull { entry ->
            val targetWs = entry.workspaceId?.takeIf { it in boundSet }
                ?: if (entry.workspaceId == null) workspaceId else null
            targetWs?.let { entry.copy(workspaceId = it) }
        }.distinct()
    }
    if (editedFiles.isEmpty()) return

    val scopeResult = remember(workspaceCwd, workspaceCwdScoped) {
        runCatching { WorkspaceFilesScope.normalize(workspaceCwd).takeIf { workspaceCwdScoped } }
    }
    var selectedEntry by remember { mutableStateOf<EditedFileEntry?>(null) }
    var expanded by remember { mutableStateOf(false) }
    val visibleFiles = if (expanded) editedFiles else editedFiles.take(DEFAULT_VISIBLE_COUNT)
    val hasMore = editedFiles.size > DEFAULT_VISIBLE_COUNT

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        visibleFiles.forEach { entry ->
            val fileName = remember(entry.path) { entry.path.substringAfterLast('/') }
            Card(
                onClick = {
                    val targetWs = entry.workspaceId
                    val isPrimaryTarget = targetWs == workspaceId
                    if (onPreviewFileRequest != null) {
                        onPreviewFileRequest(WorkspacePreviewRequest(path = entry.path, workspaceId = targetWs))
                    } else if (onPreviewFile != null && isPrimaryTarget) {
                        onPreviewFile(entry.path)
                    } else if (!isPrimaryTarget || scopeResult.isSuccess) {
                        selectedEntry = entry
                    }
                },
                shape = MaterialTheme.shapes.small,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.File02,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = fileName,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 200.dp),
                    )
                }
            }
        }
        if (hasMore && !expanded) {
            Card(
                onClick = { expanded = true },
                shape = MaterialTheme.shapes.small,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                Text(
                    text = "+${editedFiles.size - DEFAULT_VISIBLE_COUNT}",
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }

    selectedEntry?.let { entry ->
        val targetWs = entry.workspaceId ?: return@let
        val isPrimaryTarget = targetWs == workspaceId
        if (!isPrimaryTarget || scopeResult.isSuccess) {
            EditedFileActionsSheet(
                workspaceId = targetWs,
                path = entry.path,
                filesScope = if (isPrimaryTarget) scopeResult.getOrThrow() else null,
                onDismiss = { selectedEntry = null },
            )
        }
    }
}

data class WorkspacePreviewRequest(
    val path: String,
    val fallbackPath: String? = null,
    val startLine: Int? = null,
    val endLine: Int? = null,
    val workspaceId: String? = null,
)

private const val MAX_PREVIEW_BYTES = 8L * 1024 * 1024
private val PREVIEW_IMAGE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "avif", "ico", "svg",
)

private sealed interface LoadedWorkspacePreview {
    val resolvedPath: String

    data class Text(override val resolvedPath: String, val text: String) : LoadedWorkspacePreview
    data class Image(override val resolvedPath: String, val cacheFilePath: String) : LoadedWorkspacePreview
    data class Binary(override val resolvedPath: String, val sizeBytes: Long) : LoadedWorkspacePreview
    data class TooLarge(override val resolvedPath: String, val sizeBytes: Long) : LoadedWorkspacePreview
}

internal fun computeSourceLineCharRange(text: String, startLine: Int, endLine: Int): IntRange? {
    if (startLine < 1 || text.isEmpty()) return null
    val targetStart = startLine
    val targetEnd = maxOf(startLine, endLine)
    var currentLine = 1
    var index = 0
    var charStart = -1
    var charEnd = text.length

    while (index <= text.length) {
        if (currentLine == targetStart && charStart < 0) {
            charStart = index
        }
        val nextNewline = if (index < text.length) text.indexOf('\n', index) else -1
        if (currentLine == targetEnd) {
            charEnd = if (nextNewline >= 0) nextNewline else text.length
            break
        }
        if (nextNewline < 0) {
            if (charStart < 0) {
                val lastNewline = text.lastIndexOf('\n')
                charStart = if (lastNewline >= 0) lastNewline + 1 else 0
            }
            charEnd = text.length
            break
        }
        index = nextNewline + 1
        currentLine++
    }
    if (charStart < 0) return null
    return charStart..maxOf(charStart, charEnd)
}

private fun sanitizeSingleFileName(path: String): String {
    val raw = path.substringAfterLast('/').trim()
    val cleaned = raw.replace('/', '_').replace('\\', '_').replace("\u0000", "")
    return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "file" else cleaned
}

private fun formatPreviewSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

private fun classifyWorkspacePreviewError(
    context: Context,
    error: Throwable?,
    filesScope: String?,
): String {
    val msg = error?.message.orEmpty()
    return when {
        error is WorkspaceFileReadLimitExceededException || msg.contains("too large", ignoreCase = true) ->
            context.getString(R.string.workspace_preview_too_large, 8)
        (filesScope != null && msg.contains(WorkspaceFilesScope.outsideMessage(filesScope))) ||
            (msg.contains("outside", ignoreCase = true) && (msg.contains("scope", ignoreCase = true) || msg.contains("directory", ignoreCase = true))) ||
            msg.contains("not available in this", ignoreCase = true) ||
            msg.contains("reserved", ignoreCase = true) ->
            context.getString(R.string.workspace_preview_out_of_scope)
        error is FileNotFoundException ||
            error is NoSuchFileException ||
            msg.contains("not found", ignoreCase = true) ||
            msg.contains("does not exist", ignoreCase = true) ||
            msg.contains("No such file", ignoreCase = true) ->
            context.getString(R.string.workspace_preview_not_found)
        else -> context.getString(R.string.chat_input_file_read_failed, msg)
    }
}

private fun extractEditorRevealSnippet(
    text: String,
    charRange: IntRange?,
    layout: TextLayoutResult?,
    scrollY: Int,
): String {
    if (text.isBlank()) return ""
    val slice = when {
        charRange != null -> {
            val s = charRange.first.coerceIn(0, text.length)
            val e = charRange.last.coerceIn(s, text.length)
            text.substring(s, e)
        }
        layout != null && scrollY > 0 -> {
            val line = layout.getLineForVerticalPosition(scrollY.toFloat())
            val s = layout.getLineStart(line).coerceIn(0, text.length)
            val e = layout.getLineEnd(line, visibleEnd = false).coerceIn(s, text.length)
            text.substring(s, e)
        }
        else -> ""
    }
    return slice.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() }
        ?.take(160)
        .orEmpty()
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun EditedFilePreview(
    workspaceId: String,
    path: String,
    workspaceCwd: String?,
    workspaceCwdScoped: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    fallbackPath: String? = null,
    startLine: Int? = null,
    endLine: Int? = null,
    showCloseButton: Boolean = true,
    backEnabled: Boolean = true,
    visible: Boolean = true,
    readPreview: (suspend () -> ByteArray)? = null,
    onQuote: ((String) -> Unit)? = null,
    onOpenEditor: ((relativePath: String, reveal: String) -> Unit)? = null,
) {
    val repository: WorkspaceRepository = koinInject()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val coroutineScope = rememberCoroutineScope()
    val dismiss = rememberUpdatedState(onDismiss)
    val detector = remember(context) {
        GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onDoubleTap(e: MotionEvent): Boolean {
                dismiss.value()
                return true
            }
        })
    }
    val scopeResult = remember(workspaceCwd, workspaceCwdScoped) {
        runCatching { WorkspaceFilesScope.normalize(workspaceCwd).takeIf { workspaceCwdScoped } }
    }
    var content by remember(workspaceId, path, fallbackPath, scopeResult) {
        mutableStateOf<Result<LoadedWorkspacePreview>?>(null)
    }
    var tempImageFile by remember { mutableStateOf<File?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            tempImageFile?.let { file ->
                file.delete()
                file.parentFile?.delete()
            }
        }
    }
    var retry by remember { mutableStateOf(0) }
    var showActions by remember { mutableStateOf(false) }
    var readingOpen by remember(workspaceId, path) { mutableStateOf(false) }

    LaunchedEffect(workspaceId, path, fallbackPath, scopeResult, retry) {
        content = null
        content = try {
            val scope = scopeResult.getOrThrow()
            val (resolvedPath, bytes, sizeBytes, tooLarge) = if (readPreview != null) {
                val raw = readPreview()
                Quadruple(path, raw, raw.size.toLong(), false)
            } else {
                val res = repository.readRootfsPreview(
                    id = workspaceId,
                    path = path,
                    maxBytes = MAX_PREVIEW_BYTES,
                    filesScope = scope,
                    fallbackPath = fallbackPath,
                )
                Quadruple(res.resolvedPath, res.bytes, res.sizeBytes, res.tooLarge)
            }
            if (tooLarge || bytes == null) {
                Result.success(LoadedWorkspacePreview.TooLarge(resolvedPath, sizeBytes))
            } else {
                val ext = resolvedPath.substringAfterLast('.', "").lowercase()
                val loadedValue = if (ext in PREVIEW_IMAGE_EXTENSIONS) {
                    val cacheFile = withContext(Dispatchers.IO) {
                        val dir = File(context.cacheDir, "workspace_preview/${Uuid.random()}")
                        dir.mkdirs()
                        val out = File(dir, sanitizeSingleFileName(resolvedPath))
                        out.writeBytes(bytes)
                        out
                    }
                    tempImageFile?.let { prev ->
                        prev.delete()
                        prev.parentFile?.delete()
                    }
                    tempImageFile = cacheFile
                    LoadedWorkspacePreview.Image(resolvedPath, cacheFile.absolutePath)
                } else {
                    val decodedText = withContext(Dispatchers.Default) {
                        runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }
                            .getOrNull()
                            ?.removePrefix("\uFEFF")
                            ?.takeUnless { '\u0000' in it }
                    }
                    if (decodedText != null) {
                        LoadedWorkspacePreview.Text(resolvedPath, decodedText)
                    } else {
                        LoadedWorkspacePreview.Binary(resolvedPath, sizeBytes)
                    }
                }
                Result.success(loadedValue)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    val loaded = content
    val activePath = loaded?.getOrNull()?.resolvedPath ?: path
    val safeFileName = remember(activePath) { sanitizeSingleFileName(activePath) }
    val showLineFocus = startLine != null && (startLine > 1 || (endLine != null && endLine > startLine))
    val headerTitle = remember(activePath, startLine, endLine, showLineFocus) {
        val base = activePath.substringAfterLast('/')
        if (showLineFocus) {
            val badge = if (endLine != null && endLine > startLine!!) "L$startLine–$endLine" else "L$startLine"
            "$base · $badge"
        } else {
            base
        }
    }

    val editableRelativePath by produceState<String?>(null, workspaceId, activePath, scopeResult, onOpenEditor != null) {
        value = if (onOpenEditor == null || scopeResult.isFailure) {
            null
        } else {
            runCatching {
                repository.filesRelativePath(workspaceId, activePath, scopeResult.getOrNull())
                    ?.takeIf { it.isNotEmpty() }
            }.getOrNull()
        }
    }

    var currentRevealExtractor by remember { mutableStateOf<() -> String>({ "" }) }

    suspend fun exportToStream(open: () -> OutputStream) {
        val bytes = readPreview?.invoke()
        val exportPath = activePath
        val scope = scopeResult.getOrThrow()
        withContext(Dispatchers.IO) {
            open().use { output ->
                if (bytes != null) output.write(bytes)
                else repository.exportRootfsFile(workspaceId, exportPath, output, scope)
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        coroutineScope.launch {
            try {
                exportToStream { checkNotNull(context.contentResolver.openOutputStream(uri)) }
                showActions = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toaster.show(e.message.orEmpty(), type = ToastType.Error)
            }
        }
    }

    fun openExternally() {
        coroutineScope.launch {
            try {
                val dir = File(context.cacheDir, "workspace_share/${Uuid.random()}")
                val file = File(dir, safeFileName)
                exportToStream {
                    dir.mkdirs()
                    file.outputStream()
                }
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file,
                )
                val ext = file.extension.lowercase()
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(intent, null))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toaster.show(context.getString(R.string.file_manager_open_failed), type = ToastType.Error)
            }
        }
    }

    BackHandler(enabled = backEnabled, onBack = onDismiss)
    Surface(
        modifier = modifier.fillMaxSize()
            .amoledOutline(MaterialTheme.shapes.medium)
            .semantics { testTagsAsResourceId = true }
            .testTag("workspace-file-preview"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = headerTitle,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                val targetRelativePath = editableRelativePath
                if (onOpenEditor != null && targetRelativePath != null && loaded?.getOrNull() is LoadedWorkspacePreview.Text) {
                    IconButton(
                        onClick = { onOpenEditor(targetRelativePath, currentRevealExtractor()) },
                        modifier = Modifier.testTag("workspace-file-preview-edit"),
                    ) {
                        Icon(HugeIcons.PencilEdit01, stringResource(R.string.edit))
                    }
                }
                IconButton(
                    onClick = { showActions = true },
                    enabled = scopeResult.isSuccess && (readPreview == null || content?.isSuccess == true),
                ) {
                    Icon(HugeIcons.MoreVertical, stringResource(R.string.more_options))
                }
                if (showCloseButton) {
                    IconButton(onClick = onDismiss, modifier = Modifier.testTag("workspace-file-preview-close")) {
                        Icon(HugeIcons.Cancel01, stringResource(R.string.workspace_terminal_close))
                    }
                }
            }

            val isImagePreview = loaded?.getOrNull() is LoadedWorkspacePreview.Image
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .then(if (isImagePreview) Modifier else Modifier.motionEventSpy { detector.onTouchEvent(it) }),
            ) {
                when {
                    loaded == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    loaded.isFailure -> Column(
                        Modifier.align(Alignment.Center).padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            classifyWorkspacePreviewError(
                                context = context,
                                error = loaded.exceptionOrNull(),
                                filesScope = scopeResult.getOrNull(),
                            ),
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                        )
                        TextButton(onClick = { retry++ }) {
                            Text(stringResource(R.string.workspace_editor_retry))
                        }
                    }
                    else -> when (val value = loaded.getOrThrow()) {
                        is LoadedWorkspacePreview.Image -> {
                            val maxDimPx = remember(context) {
                                val dm = context.resources.displayMetrics
                                (maxOf(dm.widthPixels, dm.heightPixels) * 2).coerceIn(2048, 4096)
                            }
                            val pagerState = rememberZoomablePagerState(initialPage = 0) { 1 }
                            ImagePager(
                                modifier = Modifier.fillMaxSize(),
                                pagerState = pagerState,
                                imageLoader = {
                                    val request = remember(context, value.cacheFilePath, maxDimPx) {
                                        ImageRequest.Builder(context)
                                            .data(value.cacheFilePath)
                                            .size(maxDimPx, maxDimPx)
                                            .precision(Precision.INEXACT)
                                            .build()
                                    }
                                    val painter = rememberAsyncImagePainter(request)
                                    Pair(painter, painter.intrinsicSize)
                                },
                            )
                        }

                        is LoadedWorkspacePreview.Binary -> {
                            val extLabel = activePath.substringAfterLast('.', "").uppercase(Locale.US)
                            val metaLabel = if (extLabel.isNotEmpty()) {
                                "$extLabel · ${formatPreviewSize(value.sizeBytes)}"
                            } else {
                                formatPreviewSize(value.sizeBytes)
                            }
                            Column(
                                modifier = Modifier.align(Alignment.Center).padding(horizontal = 24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.workspace_preview_binary_hint, metaLabel),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    FilledTonalButton(onClick = ::openExternally) {
                                        Text(stringResource(R.string.file_manager_open_with))
                                    }
                                    OutlinedButton(onClick = { exportLauncher.launch(safeFileName) }) {
                                        Text(stringResource(R.string.common_export))
                                    }
                                }
                            }
                        }

                        is LoadedWorkspacePreview.TooLarge -> {
                            Column(
                                modifier = Modifier.align(Alignment.Center).padding(horizontal = 24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.workspace_preview_too_large, 8),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                OutlinedButton(onClick = { exportLauncher.launch(safeFileName) }) {
                                    Text(stringResource(R.string.common_export))
                                }
                            }
                        }

                        is LoadedWorkspacePreview.Text -> {
                            val text = value.text
                            val state = remember(text) { TextFieldState(text) }
                            val scroll = rememberScrollState()
                            var layout by remember(state) { mutableStateOf<TextLayoutResult?>(null) }
                            var layoutVersion by remember(state) { mutableIntStateOf(0) }
                            var readingViewport by remember(state) { mutableStateOf(IntSize.Zero) }
                            val charRange = remember(text, startLine, endLine) {
                                if (startLine != null) {
                                    computeSourceLineCharRange(text, startLine, endLine ?: startLine)
                                } else {
                                    null
                                }
                            }

                            DisposableEffect(state, charRange) {
                                currentRevealExtractor = {
                                    extractEditorRevealSnippet(
                                        text = text,
                                        charRange = charRange,
                                        layout = Snapshot.withoutReadObservation { layout },
                                        scrollY = scroll.value,
                                    )
                                }
                                onDispose { }
                            }

                            LaunchedEffect(state, startLine, endLine, charRange) {
                                if (startLine != null && startLine > 1 && charRange != null) {
                                    var targetY = 0
                                    snapshotFlow { Triple(layoutVersion, scroll.maxValue, readingViewport.height) }
                                        .first { (_, maxScroll, viewportH) ->
                                            val currentLayout = Snapshot.withoutReadObservation { layout } ?: return@first false
                                            if (viewportH <= 0) return@first false
                                            val visualLine = currentLayout.getLineForOffset(charRange.first.coerceIn(0, text.length))
                                            targetY = (currentLayout.getLineTop(visualLine).toInt() - viewportH / 4).coerceAtLeast(0)
                                            targetY == 0 || maxScroll > 0 || currentLayout.size.height <= viewportH
                                        }
                                    scroll.scrollTo(targetY.coerceIn(0, scroll.maxValue))
                                }
                            }

                            var highlightDismissed by remember(state, startLine, endLine) {
                                mutableStateOf(!showLineFocus)
                            }
                            LaunchedEffect(state) {
                                snapshotFlow { !state.selection.collapsed }.first { it }
                                highlightDismissed = true
                            }
                            val dark = LocalDarkMode.current
                            val lineHighlightBg = (LocalReadingColors.current?.link ?: MaterialTheme.colorScheme.primary)
                                .copy(alpha = if (dark) 0.15f else 0.10f)
                            val readingSelection = rememberReadingSelection()
                            val combinedOutputTransformation = remember(
                                readingSelection,
                                highlightDismissed,
                                charRange,
                                lineHighlightBg,
                            ) {
                                OutputTransformation {
                                    with(readingSelection) { transformOutput() }
                                    if (!highlightDismissed && charRange != null && selection.collapsed && length > 0) {
                                        val s = charRange.first.coerceIn(0, length)
                                        val e = maxOf(charRange.last, minOf(s + 1, length)).coerceIn(s, length)
                                        if (s < e) {
                                            addStyle(SpanStyle(background = lineHighlightBg), s, e)
                                        }
                                    }
                                }
                            }

                            if (readingOpen) {
                                val anchor = layout?.let { it.getLineStart(it.getLineForVerticalPosition(scroll.value.toFloat())) }
                                ReadingPanel(
                                    ReadingScene.PREVIEW, state.readingSample(anchor ?: 0),
                                    viewport = if (visible) readingViewport else IntSize.Zero,
                                ) { readingOpen = false }
                            }
                            ReadingSurface(ReadingScene.PREVIEW, Modifier.fillMaxSize(), onViewport = { readingViewport = it }) {
                                CompositionLocalProvider(LocalTextSelectionColors provides readingFieldSelectionColors()) {
                                    BasicTextField(
                                        state = state,
                                        readOnly = true,
                                        scrollState = scroll,
                                        onTextLayout = { current ->
                                            val next = current()
                                            val changed = Snapshot.withoutReadObservation {
                                                val prev = layout
                                                layout = next
                                                next != null && (prev == null || prev.size != next.size || prev.lineCount != next.lineCount)
                                            }
                                            if (changed) layoutVersion++
                                        },
                                        outputTransformation = combinedOutputTransformation,
                                        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)
                                            .workspaceQuote(state, onQuote).testTag("workspace-file-preview-text"),
                                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                                            color = MaterialTheme.colorScheme.onSurface,
                                            fontFamily = FontFamily.Monospace,
                                        ),
                                    )
                                }
                                if (text.isEmpty()) {
                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                        Text(stringResource(R.string.workspace_editor_empty))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (showActions) {
        EditedFileActionsSheet(
            workspaceId = workspaceId,
            path = activePath,
            filesScope = scopeResult.getOrThrow(),
            readPreview = readPreview,
            onExportClick = {
                exportLauncher.launch(safeFileName)
            },
            onReading = if (loaded?.getOrNull() is LoadedWorkspacePreview.Text) ({
                showActions = false
                readingOpen = true
            }) else null,
            onDismiss = { showActions = false },
        )
    }
}

private data class Quadruple<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D,
)

@Composable
private fun EditedFileActionsSheet(
    workspaceId: String,
    path: String,
    filesScope: String? = null,
    readPreview: (suspend () -> ByteArray)? = null,
    onExportClick: (() -> Unit)? = null,
    onReading: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    suspend fun export(open: () -> OutputStream) {
        // Opening a document provider can suspend for an arbitrary time. Never resolve a checked
        // preview's path again after handing control to the provider.
        val bytes = readPreview?.invoke()
        withContext(Dispatchers.IO) {
            open().use { output ->
                if (bytes != null) output.write(bytes)
                else workspaceRepository.exportRootfsFile(workspaceId, path, output, filesScope)
            }
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                export { checkNotNull(context.contentResolver.openOutputStream(uri)) }
                onDismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toaster.show(e.message.orEmpty(), type = ToastType.Error)
            }
        }
    }
    val fileName = remember(path) { sanitizeSingleFileName(path) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = fileName,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (onReading != null) TextButton(onClick = onReading) {
                    Text(stringResource(R.string.reading_appearance))
                }
            }
            Card(
                onClick = {
                    if (onExportClick != null) {
                        onExportClick()
                    } else {
                        exportLauncher.launch(fileName)
                    }
                },
                shape = MaterialTheme.shapes.medium,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier
                        .padding(16.dp)
                        .fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = HugeIcons.FileImport,
                        contentDescription = null,
                        modifier = Modifier.padding(4.dp),
                    )
                    Text(
                        text = stringResource(R.string.common_export),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }
            Card(
                onClick = {
                    scope.launch {
                        try {
                            val dir = File(context.cacheDir, "workspace_share/${Uuid.random()}")
                            val file = File(dir, fileName)
                            export {
                                dir.mkdirs()
                                file.outputStream()
                            }
                            val uri = FileProvider.getUriForFile(
                                context,
                                "${context.packageName}.fileprovider",
                                file,
                            )
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "application/octet-stream"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(intent, null))
                            onDismiss()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            toaster.show(e.message.orEmpty(), type = ToastType.Error)
                        }
                    }
                },
                shape = MaterialTheme.shapes.medium,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier
                        .padding(16.dp)
                        .fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = HugeIcons.Share08,
                        contentDescription = null,
                        modifier = Modifier.padding(4.dp),
                    )
                    Text(
                        text = stringResource(R.string.common_share),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }
        }
    }
}

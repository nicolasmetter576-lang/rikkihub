package me.rerere.rikkihub.ui.pages.chat.board

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.Base64
import androidx.core.content.FileProvider
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.RadioButton
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import me.rerere.rikkihub.ui.components.ui.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.scale
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import me.rerere.ai.provider.ModelType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete02
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.ai.UsageStatsService
import me.rerere.rikkihub.data.ai.tools.isToolCapableChatModel
import me.rerere.rikkihub.data.board.BoardBackgroundMode
import me.rerere.rikkihub.data.board.BoardDiceBridge
import me.rerere.rikkihub.data.board.BoardKind
import me.rerere.rikkihub.data.board.BoardLogEntry
import me.rerere.rikkihub.data.board.BoardMap
import me.rerere.rikkihub.data.board.BoardOfflineHtmlExporter
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.BoardOpException
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.board.BoardReachableAssets
import me.rerere.rikkihub.data.board.BoardRevisionSource
import me.rerere.rikkihub.data.board.BoardSafeCss
import me.rerere.rikkihub.data.board.BoardSnapshot
import me.rerere.rikkihub.data.board.BoardSnapshotRenderer
import me.rerere.rikkihub.data.board.BoardStateFilter
import me.rerere.rikkihub.data.board.BoardTemplates
import me.rerere.rikkihub.data.board.BoardWorker
import me.rerere.rikkihub.data.board.listAvailableBoardImageGenModels
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.BoardView
import me.rerere.rikkihub.data.repository.boardKind
import me.rerere.rikkihub.ui.components.ai.ModelSelector
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.utils.ImageUtils
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.JsonInstantPretty
import me.rerere.rikkihub.utils.formatNumber
import me.rerere.rikkihub.utils.writeClipboardText
import org.koin.compose.koinInject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlin.uuid.Uuid

private val SAFE_DATA_IMAGE_BASE64 = Regex("^data:image/(png|jpeg|webp|gif);base64,([A-Za-z0-9+/=\\r\\n]+)$", RegexOption.IGNORE_CASE)

private fun boardExportCacheFile(context: Context, handle: String, ext: String): File =
    File(context.cacheDir, "board-export-$handle.$ext")

private fun safeExportBaseName(rawName: String): String =
    rawName.trim()
        .replace(Regex("[^a-zA-Z0-9._\\-\\u4E00-\\u9FFF]+"), "_")
        .trim('_')
        .take(48)
        .ifEmpty { "board" }

@Composable
fun BoardSheets(board: ChatBoard, onOpenSteward: () -> Unit = {}, onOpenCollaboration: () -> Unit = {}) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val appScope: AppScope = koinInject()
    val repository: BoardRepository = koinInject()
    val presetRegistry: BoardPresetRegistry = koinInject()
    val snapshotRenderer: BoardSnapshotRenderer = koinInject()
    val uiScope = rememberCoroutineScope()

    var pendingExportHandle by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingExportExt by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingExportMime by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingExportFileName by rememberSaveable { mutableStateOf<String?>(null) }
    // A picker result must not inherit a different editor's authority after recreation.
    var mapHandle by rememberSaveable { mutableStateOf<String?>(null) }
    var mapExport by remember(board) { mutableStateOf<PendingBoardExport.Source?>(null) }
    var stagingExport by remember(board) { mutableStateOf(false) }

    var retryExportHandle by rememberSaveable { mutableStateOf<String?>(null) }
    var retryExportExt by rememberSaveable { mutableStateOf<String?>(null) }
    var retryExportMime by rememberSaveable { mutableStateOf<String?>(null) }
    var retryExportFileName by rememberSaveable { mutableStateOf<String?>(null) }

    var pendingPngHandle by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingPngFileName by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingPngTruncated by rememberSaveable { mutableStateOf(false) }
    var renderingPng by remember { mutableStateOf(false) }

    val exportSuccess = stringResource(R.string.board_export_success)

    val handleSafExportResult: (Uri?) -> Unit = { uri ->
        val handle = pendingExportHandle
        val ext = pendingExportExt
        val mime = pendingExportMime
        val fileName = pendingExportFileName
        pendingExportHandle = null
        pendingExportExt = null
        pendingExportMime = null
        pendingExportFileName = null
        if (handle != null && ext != null) {
            val cacheFile = boardExportCacheFile(context, handle, ext)
            val fromEditor = handle == mapHandle
            val request = mapExport
            if (uri == null) {
                if (fromEditor) {
                    mapHandle = null
                    mapExport = null
                }
                if (handle != pendingPngHandle) {
                    appScope.launch(Dispatchers.IO) { runCatching { cacheFile.delete() } }
                }
            } else {
                appScope.launch(Dispatchers.IO) {
                    if (fromEditor && (request == null || !board.canExportMap(request))) {
                        cacheFile.delete()
                        withContext(Dispatchers.Main) {
                            mapHandle = null
                            mapExport = null
                            toaster.show(context.getString(R.string.board_source_changed), type = ToastType.Error)
                        }
                        return@launch
                    }
                    val result = runCatching {
                        if (!cacheFile.isFile) error("export cache missing")
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            cacheFile.inputStream().use { input ->
                                input.copyTo(out)
                            }
                            out.flush()
                        } ?: error("cannot open output stream")
                    }
                    if (result.isSuccess && handle != pendingPngHandle) {
                        runCatching { cacheFile.delete() }
                    }
                    withContext(Dispatchers.Main) {
                        result.onSuccess {
                            if (fromEditor) {
                                mapHandle = null
                                mapExport = null
                            }
                            val msg = when (ext) {
                                "json" -> exportSuccess
                                "html" -> context.getString(R.string.chat_page_export_success, "HTML")
                                "png" -> context.getString(R.string.chat_page_export_success, "PNG")
                                else -> exportSuccess
                            }
                            toaster.show(msg, type = ToastType.Success)
                            if (handle == pendingPngHandle) {
                                pendingPngHandle = null
                                pendingPngFileName = null
                                pendingPngTruncated = false
                                appScope.launch(Dispatchers.IO) { runCatching { cacheFile.delete() } }
                            }
                        }.onFailure { err ->
                            retryExportHandle = handle
                            retryExportExt = ext
                            retryExportMime = mime
                            retryExportFileName = fileName
                            toaster.show(
                                context.getString(R.string.board_export_failed, err.message ?: "error"),
                                type = ToastType.Error,
                            )
                        }
                    }
                }
            }
        }
    }

    val jsonExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
        handleSafExportResult,
    )
    val htmlExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/html"),
        handleSafExportResult,
    )
    val pngExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("image/png"),
        handleSafExportResult,
    )

    val launchSafForCachedFile: (handle: String, fileName: String, ext: String, mime: String) -> Unit =
        { handle, fileName, ext, mime ->
            pendingExportHandle = handle
            pendingExportExt = ext
            pendingExportMime = mime
            pendingExportFileName = fileName
            when (mime) {
                "text/html" -> htmlExportLauncher.launch(fileName)
                "image/png" -> pngExportLauncher.launch(fileName)
                else -> jsonExportLauncher.launch(fileName)
            }
        }

    fun launchTextExport(
        fileName: String, content: String, ext: String, mime: String, editedMap: PendingBoardExport.Source? = null,
    ) {
        if (stagingExport || pendingExportHandle != null || retryExportHandle != null) return
        stagingExport = true
        val handle = Uuid.random().toString()
        uiScope.launch {
            val writeResult = withContext(Dispatchers.IO) {
                runCatching { boardExportCacheFile(context, handle, ext).writeText(content, Charsets.UTF_8) }
            }
            writeResult.onSuccess {
                if (editedMap != null) {
                    if (!board.canExportMap(editedMap)) {
                        withContext(Dispatchers.IO) { boardExportCacheFile(context, handle, ext).delete() }
                        stagingExport = false
                        toaster.show(context.getString(R.string.board_source_changed), type = ToastType.Error)
                        return@launch
                    }
                    mapHandle = handle
                    mapExport = editedMap
                }
                stagingExport = false
                launchSafForCachedFile(handle, fileName, ext, mime)
            }.onFailure { err ->
                stagingExport = false
                toaster.show(
                    context.getString(R.string.board_export_failed, err.message ?: "error"),
                    type = ToastType.Error,
                )
            }
        }
    }

    val launchExport: (fileName: String, json: String) -> Unit = { fileName, json ->
        launchTextExport(fileName, json, "json", "application/json")
    }

    val launchHtmlExport: (boardTitle: String, view: BoardView, payload: JsonObject) -> Unit =
        { boardTitle, currentView, payload ->
            uiScope.launch {
                val built = withContext(Dispatchers.IO) {
                    runCatching {
                        val catalog = presetRegistry.ensureLoaded()
                        val revealHidden = currentView.settings.revealHidden
                        val reachableNames = BoardReachableAssets.collectReferencedAssetNames(
                            snapshot = currentView.snapshot,
                            blobs = currentView.blobs,
                            revealHidden = revealHidden,
                        )
                        val (inlineAssets, missingAssets) = collectReachableInlineAssets(
                            repository = repository,
                            boardId = currentView.board.id,
                            reachableNames = reachableNames,
                        )
                        val fogOnlyHiddenEntities = if (revealHidden) {
                            emptySet()
                        } else {
                            BoardMap.collectFogOnlyHiddenEntityIds(
                                snapshot = currentView.snapshot,
                                blobs = currentView.blobs,
                                state = currentView.snapshot.state,
                                revealHidden = false,
                            )
                        }
                        val sanitized = BoardOfflineHtmlExporter.sanitizePayloadForOfflineExport(
                            payload = payload,
                            revealHidden = revealHidden,
                            inlineAssets = inlineAssets,
                            omitEntityIds = fogOnlyHiddenEntities,
                        )
                        val boardHtml = context.assets.open("board/board.html").bufferedReader(Charsets.UTF_8).use {
                            it.readText()
                        }
                        val (cssPaths, jsPaths) = BoardOfflineHtmlExporter.parseBoardHtmlAssetOrder(boardHtml)
                        val cssFiles = cssPaths.map { rel ->
                            rel to context.assets.open("board/$rel").bufferedReader(Charsets.UTF_8).use { it.readText() }
                        }
                        val jsFiles = jsPaths.map { rel ->
                            rel to context.assets.open("board/$rel").bufferedReader(Charsets.UTF_8).use { it.readText() }
                        }
                        val html = BoardOfflineHtmlExporter.buildHtml(
                            title = boardTitle,
                            sanitizedPayload = sanitized.payload,
                            cssFiles = cssFiles,
                            jsFiles = jsFiles,
                            iconPacksJson = catalog.runtimeIconPacksJson,
                            exportedAtIso = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date()),
                        )
                        Triple(html, sanitized.omittedFreePanelTitles, missingAssets)
                    }
                }
                built.onSuccess { (html, omittedFree, missingAssets) ->
                    if (omittedFree.isNotEmpty() || missingAssets.isNotEmpty()) {
                        val parts = buildList {
                            if (omittedFree.isNotEmpty()) add("已省略 ${omittedFree.size} 个自定义脚本面板")
                            if (missingAssets.isNotEmpty()) add("${missingAssets.size} 张图片缺失")
                        }
                        toaster.show(parts.joinToString(" · "), type = ToastType.Info)
                    }
                    launchTextExport("${safeExportBaseName(boardTitle)}.html", html, "html", "text/html")
                }.onFailure { err ->
                    toaster.show(
                        context.getString(R.string.board_export_failed, err.message ?: "error"),
                        type = ToastType.Error,
                    )
                }
            }
        }

    val launchPngExport: (boardTitle: String, view: BoardView, payload: JsonObject) -> Unit =
        { boardTitle, currentView, payload ->
            if (!renderingPng) {
                renderingPng = true
                toaster.show(context.getString(R.string.board_export_rendering), type = ToastType.Info)
                val previousPng = pendingPngHandle
                uiScope.launch {
                    val handle = Uuid.random().toString()
                    val cacheFile = boardExportCacheFile(context, handle, "png")
                    val result = runCatching {
                        if (previousPng != null) {
                            withContext(Dispatchers.IO) {
                                runCatching { boardExportCacheFile(context, previousPng, "png").delete() }
                            }
                        }
                        val allowedAssets = withContext(Dispatchers.Default) {
                            BoardReachableAssets.collectReferencedAssetNames(
                                snapshot = currentView.snapshot,
                                blobs = currentView.blobs,
                                revealHidden = currentView.settings.revealHidden,
                            )
                        }
                        snapshotRenderer.renderLongPng(
                            payload = payload,
                            boardId = currentView.board.id,
                            cacheFile = cacheFile,
                            allowedAssets = allowedAssets,
                        ) ?: error("render failed")
                    }
                    renderingPng = false
                    result.onSuccess { res ->
                        if (res.missingAssets.isNotEmpty()) {
                            toaster.show("${res.missingAssets.size} 张图片缺失", type = ToastType.Info)
                        }
                        pendingPngHandle = handle
                        pendingPngFileName = "${safeExportBaseName(boardTitle)}.png"
                        pendingPngTruncated = res.truncated
                    }.onFailure { err ->
                        appScope.launch(Dispatchers.IO) { runCatching { cacheFile.delete() } }
                        toaster.show(
                            context.getString(R.string.board_export_failed, err.message ?: "error"),
                            type = ToastType.Error,
                        )
                    }
                }
            }
        }

    LaunchedEffect(board.pendingExportMap) {
        val req = board.pendingExportMap ?: return@LaunchedEffect
        board.pendingExportMap = null
        launchTextExport(req.fileName, req.json, "json", "application/json", editedMap = req.source)
    }

    val pngHandle = pendingPngHandle
    if (pngHandle != null) {
        val pngFileName = pendingPngFileName ?: "board.png"
        val pngCacheFile = boardExportCacheFile(context, pngHandle, "png")
        AlertDialog(
            onDismissRequest = {
                pendingPngHandle = null
                pendingPngFileName = null
                pendingPngTruncated = false
                appScope.launch(Dispatchers.IO) { runCatching { pngCacheFile.delete() } }
            },
            title = { Text(stringResource(R.string.board_export_share_png)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                    Text(pngFileName, style = MaterialTheme.typography.bodyMedium)
                    if (pendingPngTruncated) {
                        Text(
                            stringResource(R.string.board_export_png_truncated),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                    TextButton(onClick = {
                        launchSafForCachedFile(pngHandle, pngFileName, "png", "image/png")
                    }) {
                        Text(stringResource(R.string.board_export_save_file))
                    }
                    TextButton(onClick = {
                        val shareResult = runCatching {
                            val uri = FileProvider.getUriForFile(
                                context,
                                "${context.packageName}.fileprovider",
                                pngCacheFile,
                            )
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "image/png"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                clipData = ClipData.newRawUri(pngFileName, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(
                                Intent.createChooser(
                                    intent,
                                    context.getString(R.string.chat_page_export_share_via),
                                )
                            )
                        }
                        shareResult.onSuccess {
                            // Keep cacheFile until next export or OS cache cleanup so target app can read URI.
                            pendingPngHandle = null
                            pendingPngFileName = null
                            pendingPngTruncated = false
                        }.onFailure { err ->
                            toaster.show(
                                context.getString(R.string.board_export_failed, err.message ?: "error"),
                                type = ToastType.Error,
                            )
                        }
                    }) {
                        Text(stringResource(R.string.board_export_share_now))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    pendingPngHandle = null
                    pendingPngFileName = null
                    pendingPngTruncated = false
                    appScope.launch(Dispatchers.IO) { runCatching { pngCacheFile.delete() } }
                }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    val rHandle = retryExportHandle
    val rExt = retryExportExt
    val rMime = retryExportMime
    val rFileName = retryExportFileName
    if (rHandle != null && rExt != null && rMime != null && rFileName != null) {
        AlertDialog(
            onDismissRequest = {
                val cleanupFile = boardExportCacheFile(context, rHandle, rExt)
                retryExportHandle = null
                retryExportExt = null
                retryExportMime = null
                retryExportFileName = null
                if (rHandle != pendingPngHandle) {
                    appScope.launch(Dispatchers.IO) { runCatching { cleanupFile.delete() } }
                }
            },
            title = { Text(stringResource(R.string.board_export_menu_title)) },
            text = { Text(rFileName) },
            confirmButton = {
                TextButton(onClick = {
                    retryExportHandle = null
                    retryExportExt = null
                    retryExportMime = null
                    retryExportFileName = null
                    launchSafForCachedFile(rHandle, rFileName, rExt, rMime)
                }) {
                    Text(stringResource(R.string.board_export_save_file))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    val cleanupFile = boardExportCacheFile(context, rHandle, rExt)
                    retryExportHandle = null
                    retryExportExt = null
                    retryExportMime = null
                    retryExportFileName = null
                    if (rHandle != pendingPngHandle) {
                        appScope.launch(Dispatchers.IO) { runCatching { cleanupFile.delete() } }
                    }
                }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (board.sheet == BoardSheet.SWITCH) {
        BoardSwitchSheet(board, board.view, onOpenSteward = onOpenSteward)
        return
    }
    val view = board.view ?: return
    when (board.sheet) {
        BoardSheet.SETTINGS -> key(board.conversationId, view.board.id) {
            BoardSettingsSheet(
                board = board,
                view = view,
                onOpenCollaboration = onOpenCollaboration,
                onLaunchExport = launchExport,
                onLaunchHtmlExport = { title, payload -> launchHtmlExport(title, view, payload) },
                onLaunchPngExport = { title, payload -> launchPngExport(title, view, payload) },
            )
        }
        BoardSheet.HISTORY -> key(view.board.id) { BoardHistorySheet(board, view) }
        BoardSheet.EDIT -> BoardEditSheet(board, view, onLaunchExport = launchExport)
        BoardSheet.LOG -> BoardLogSheet(board, view)
        BoardSheet.SWITCH -> Unit
        null -> Unit
    }
}

/** "换一块看板" / 新建看板面板: the create-or-pick pane; a conversation board is deleted when another takes its place. */
@Composable
private fun BoardSwitchSheet(board: ChatBoard, view: BoardView?, onOpenSteward: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = { board.sheet = null },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        SheetTitle(stringResource(if (view != null) R.string.board_switch else R.string.board_default_name))
        if (view != null && view.board.boardKind == BoardKind.CONVERSATION) {
            Text(
                stringResource(R.string.board_switch_deletes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = AppSpacing.sm),
            )
        }
        BoardCreatePane(
            board = board,
            onPicked = { board.sheet = null },
            onDesigned = {
                board.sheet = null
                board.closeSheet()
                onOpenSteward()
            },
        )
    }
}

@Composable
private fun SheetTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
    )
}

@Composable
private fun <T> Choice(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, (value, label) ->
            SegmentedButton(
                selected = value == selected,
                onClick = { onSelect(value) },
                shape = segmentShape(index, options.size),
            ) { Text(label, fontSize = 12.sp, maxLines = 1) }
        }
    }
}

@Composable
private fun BoardSettingsSheet(
    board: ChatBoard,
    view: BoardView,
    onOpenCollaboration: () -> Unit,
    onLaunchExport: (fileName: String, json: String) -> Unit,
    onLaunchHtmlExport: (boardTitle: String, payload: JsonObject) -> Unit,
    onLaunchPngExport: (boardTitle: String, payload: JsonObject) -> Unit,
) {
    val settings = view.settings
    val repository: BoardRepository = koinInject()
    val templates: BoardTemplates = koinInject()
    val uiScope = rememberCoroutineScope()
    val resolvedVars = rememberBoardVars(view).vars
    val labels = boardLabels()
    val recentDice = remember(board.currentMessages) { BoardDiceBridge.extractRecentRolls(board.currentMessages) }
    var name by remember(view.board.id) { mutableStateOf(view.board.name) }
    var instructions by remember(view.board.id) { mutableStateOf(settings.instructions) }
    var confirmUnbind by remember { mutableStateOf(false) }
    val conversationId = board.conversationId.toString()
    val binding by remember(conversationId) { repository.observeConversationBinding(conversationId) }.collectAsState(null)
    val singleUse = view.board.boardKind == BoardKind.CONVERSATION
    val detachLabel = stringResource(if (singleUse) R.string.board_delete else R.string.board_unbind)
    val settingsScroll = rememberScrollState()
    var exporting by remember { mutableStateOf(false) }
    var showImageGenModelDialog by remember { mutableStateOf(false) }
    fun flushPending() {
        val trimmedName = name.trim()
        if (trimmedName.isNotEmpty() && trimmedName != view.board.name) board.rename(trimmedName)
        if (instructions != settings.instructions) board.updateSettings { it.copy(instructions = instructions) }
    }

    if (exporting) {
        val boardTitle = name.ifBlank { view.board.name }.trim()
        val toaster = LocalToaster.current
        val context = LocalContext.current
        fun exportPayload() = boardPayload(
            view = view, mode = BoardMode.FOCUS, vars = resolvedVars, labels = labels,
            recentDice = recentDice, powerSaveMode = true,
        )
        BoardExportSheet(
            onDismiss = { exporting = false },
            onPng = { onLaunchPngExport(boardTitle, exportPayload()) },
            onHtml = { onLaunchHtmlExport(boardTitle, exportPayload()) },
            onPack = { theme, state, guide ->
                val currentInstructions = instructions
                uiScope.launch {
                    try {
                        val json = withContext(Dispatchers.IO) {
                            val combinedGuide = listOfNotNull(
                                settings.templateId?.let { templates.get(it) }?.guide,
                                currentInstructions,
                            ).filter { it.isNotBlank() }.joinToString("\n\n")
                            BoardPackCodec.exportBoard(
                                boardName = boardTitle,
                                guide = combinedGuide,
                                snapshot = view.snapshot,
                                blobs = view.blobs,
                                includeTheme = theme,
                                includeState = state,
                                includeGuide = guide,
                                embeddedAssets = collectBoardExportAssets(repository, view.board.id),
                            )
                        }
                        onLaunchExport(safeExportFileName(boardTitle), json)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        toaster.show(context.getString(R.string.board_export_failed, e.message.orEmpty()), type = ToastType.Error)
                    }
                }
            },
        )
        return
    }
    ModalBottomSheet(
        onDismissRequest = {
            flushPending()
            board.sheet = null
        },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.verticalScroll(settingsScroll).padding(horizontal = AppSpacing.sm).padding(bottom = AppSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        ) {
            SheetTitle(stringResource(R.string.board_settings))
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.board_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(
                    if (view.board.boardKind == BoardKind.PERSISTENT) R.string.board_kind_persistent else R.string.board_kind_conversation
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
            ) {
                TextButton(onClick = { flushPending(); board.sheet = BoardSheet.SWITCH }) { Text(stringResource(R.string.board_switch)) }
                if (view.board.boardKind == BoardKind.CONVERSATION) {
                    TextButton(onClick = board::makePersistent) { Text(stringResource(R.string.board_make_persistent)) }
                }
                if (binding?.boardId == view.board.id) {
                    TextButton(onClick = { confirmUnbind = true }) {
                        Text(detachLabel, color = if (singleUse) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    }
                }
                val toaster = LocalToaster.current
                val saved = stringResource(R.string.board_template_saved)
                TextButton(onClick = { board.saveAsTemplate(name.ifBlank { view.board.name }.trim()) { toaster.show(saved, type = ToastType.Success) } }) {
                    Text(stringResource(R.string.board_save_template))
                }
                TextButton(onClick = { flushPending(); exporting = true }) {
                    Text(stringResource(R.string.common_export))
                }
            }

            val appSettings = LocalSettings.current
            if (board.collaborationConfigured && board.canMaintain) {
                Text(stringResource(R.string.collab_managed), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = {
                    flushPending()
                    board.sheet = null
                    onOpenCollaboration()
                }) { Text(stringResource(R.string.collab_title)) }
            } else if (board.canMaintain) {
                val stewardModelId = settings.stewardModelId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                Text(stringResource(R.string.board_steward_model), style = MaterialTheme.typography.labelLarge)
                ModelSelector(
                    modelId = stewardModelId,
                    providers = appSettings.providers,
                    type = ModelType.CHAT,
                    allowClear = true,
                    modelFilter = { model, _ -> isToolCapableChatModel(model) },
                    onSelect = { model ->
                        val id = model.takeIf { it.modelId.isNotBlank() }?.id
                        board.updateSettings { it.copy(stewardModelId = id?.toString()) }
                    },
                )
                val stewardMissing = stewardModelId != null && appSettings.findModelById(stewardModelId) == null
                Text(
                    stringResource(if (stewardMissing) R.string.board_steward_model_missing else R.string.board_steward_model_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (stewardMissing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )

            }

            if (board.canMaintain && board.designMode != CollaborationMode.FUSION) {
                val writerModelId = settings.writerModelId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                Text(stringResource(R.string.board_writer_model), style = MaterialTheme.typography.labelLarge)
                ModelSelector(
                    modelId = writerModelId,
                    providers = appSettings.providers,
                    type = ModelType.CHAT,
                    allowClear = true,
                    onSelect = { model ->
                        val id = model.takeIf { it.modelId.isNotBlank() }?.id
                        board.updateSettings { it.copy(writerModelId = id?.toString()) }
                    },
                )
                val resolvedWriterModel = writerModelId?.let { appSettings.findModelById(it) }
                val missing = writerModelId != null && resolvedWriterModel == null
                val effectiveApiModel = when {
                    resolvedWriterModel != null -> resolvedWriterModel
                    board.managedAgyChat -> null
                    else -> appSettings.getAssistantById(board.assistantId)?.let { assistant ->
                        appSettings.findModelById(assistant.chatModelId ?: appSettings.chatModelId)
                    } ?: appSettings.findModelById(appSettings.chatModelId)
                }
                val noTools = !missing && effectiveApiModel != null && !isToolCapableChatModel(effectiveApiModel)
                Text(
                    stringResource(
                        when {
                            missing -> R.string.board_writer_model_missing
                            noTools -> R.string.board_writer_model_no_tools
                            else -> R.string.board_writer_model_agent_hint
                        }
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (missing || noTools) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (board.cliChat) {
                    Text(
                        stringResource(R.string.board_writer_model_agent_cli_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

            }

            val availableImageModels = remember(appSettings.mediaGenerationProviders) {
                listAvailableBoardImageGenModels(appSettings)
            }
            val pinnedImgProvider = settings.imageGenProviderId?.trim()?.takeIf { it.isNotEmpty() }
            val pinnedImgModel = settings.imageGenModelId?.trim()?.takeIf { it.isNotEmpty() }
            val selectedImageModel = remember(availableImageModels, pinnedImgProvider, pinnedImgModel) {
                if (pinnedImgProvider != null && pinnedImgModel != null) {
                    availableImageModels.firstOrNull {
                        it.providerId == pinnedImgProvider && it.modelId == pinnedImgModel
                    }
                } else {
                    null
                }
            }
            val imageModelMissing = (pinnedImgProvider != null || pinnedImgModel != null) && selectedImageModel == null
            val imageModelLabel = when {
                selectedImageModel != null -> "${selectedImageModel.displayName} (${selectedImageModel.providerName})"
                imageModelMissing -> pinnedImgModel ?: stringResource(R.string.board_writer_model_missing)
                else -> stringResource(R.string.board_image_gen_model_auto)
            }
            Text(stringResource(R.string.board_image_gen_model), style = MaterialTheme.typography.labelLarge)
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { showImageGenModelDialog = true },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
                ) {
                    Text(
                        text = imageModelLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (imageModelMissing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        HugeIcons.ArrowDown01,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (imageModelMissing) {
                Text(
                    stringResource(R.string.board_writer_model_missing),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { flushPending(); board.sheet = BoardSheet.LOG }) { Text(stringResource(R.string.board_log)) }
                val usageStats: UsageStatsService = koinInject()
                val tokens by remember(board.conversationId) {
                    usageStats.observeConversationTokens(UsageSource.BOARD, board.conversationId)
                }.collectAsState(initial = 0L)
                Text(
                    stringResource(R.string.board_usage_tokens, tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().formatNumber()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
            }

            Text(stringResource(R.string.board_background_mode), style = MaterialTheme.typography.labelLarge)
            Choice(
                listOf(
                    BoardBackgroundMode.HIDDEN to stringResource(R.string.board_background_hidden),
                    BoardBackgroundMode.AMBIENT to stringResource(R.string.board_background_ambient),
                ),
                settings.backgroundMode,
            ) { value -> board.updateSettings { it.copy(backgroundMode = value) } }
            if (settings.backgroundMode == BoardBackgroundMode.AMBIENT) {
                Text(stringResource(R.string.board_background_opacity), style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = settings.backgroundOpacity,
                    onValueChange = { value -> board.updateSettings { it.copy(backgroundOpacity = value) } },
                    valueRange = 0.05f..1f,
                )
            }

            Text(stringResource(R.string.board_dock_lines), style = MaterialTheme.typography.labelLarge)
            Choice(
                listOf(
                    0 to stringResource(R.string.board_dock_auto),
                    1 to "1",
                    2 to "2",
                    3 to "3",
                ),
                settings.dockMaxLines,
            ) { value ->
                board.updateSettings { it.copy(dockMaxLines = value) }
            }
            Text(stringResource(R.string.board_dock_max_height), style = MaterialTheme.typography.labelLarge)
            Choice(
                listOf(72 to "72dp", 140 to "140dp", 220 to "220dp"),
                settings.dockMaxHeightDp,
            ) { value ->
                board.updateSettings { it.copy(dockMaxHeightDp = value) }
            }

            CardGroup {
                switchItem(settings.dockEnabled, { v -> board.updateSettings { it.copy(dockEnabled = v) } }) {
                    Text(stringResource(R.string.board_dock_enabled))
                }
                switchItem(settings.dockCollapseWithIme, { v -> board.updateSettings { it.copy(dockCollapseWithIme = v) } }) {
                    Text(stringResource(R.string.board_dock_ime))
                }
                if (!board.collaborationConfigured && board.canMaintain) {
                    switchItem(
                        settings.mainAware,
                        { v -> board.updateSettings { it.copy(mainAware = v) } },
                        supportingContent = { Text(stringResource(R.string.board_main_aware_desc)) },
                    ) { Text(stringResource(R.string.board_main_aware)) }
                }
                switchItem(
                    settings.revealHidden,
                    { v -> board.updateSettings { it.copy(revealHidden = v) } },
                    supportingContent = { Text(stringResource(R.string.board_reveal_hidden_desc)) },
                ) { Text(stringResource(R.string.board_reveal_hidden)) }
                switchItem(
                    settings.ambientEnabled,
                    { v -> board.updateSettings { it.copy(ambientEnabled = v) } },
                    supportingContent = { Text(stringResource(R.string.board_ambient_effects_desc)) },
                ) { Text(stringResource(R.string.board_ambient_effects)) }
                switchItem(settings.reportInteractions, { v -> board.updateSettings { it.copy(reportInteractions = v) } }) {
                    Text(stringResource(R.string.board_report))
                }
                switchItem(settings.allowSend, { v -> board.updateSettings { it.copy(allowSend = v) } }) {
                    Text(stringResource(R.string.board_allow_send))
                }
                switchItem(view.board.locked, board::setLocked) {
                    Text(stringResource(if (board.collaborationConfigured) R.string.collab_lock else R.string.board_lock))
                }
            }

            if (board.canMaintain && board.designMode != CollaborationMode.FUSION) {
                OutlinedTextField(
                    value = instructions,
                    onValueChange = { instructions = it },
                    label = { Text(stringResource(if (board.collaborationConfigured) R.string.collab_maintenance else R.string.board_instructions)) },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )

            }

            val panels = view.displayPanels()
            if (panels.size > 1) {
                Text(stringResource(R.string.board_panel_order), style = MaterialTheme.typography.labelLarge)
                panels.forEachIndexed { index, panel ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(panel.title.ifBlank { panel.id }, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        IconButton(enabled = index > 0, onClick = { board.movePanel(panels, index, index - 1) }) {
                            Icon(HugeIcons.ArrowUp01, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                        IconButton(enabled = index < panels.lastIndex, onClick = { board.movePanel(panels, index, index + 1) }) {
                            Icon(HugeIcons.ArrowDown01, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
    if (showImageGenModelDialog) {
        val appSettings = LocalSettings.current
        val options = remember(appSettings.mediaGenerationProviders) {
            listAvailableBoardImageGenModels(appSettings)
        }
        val isAuto = settings.imageGenProviderId.isNullOrBlank() && settings.imageGenModelId.isNullOrBlank()
        AlertDialog(
            onDismissRequest = { showImageGenModelDialog = false },
            title = { Text(stringResource(R.string.board_image_gen_model)) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                board.updateSettings { it.copy(imageGenProviderId = null, imageGenModelId = null) }
                                showImageGenModelDialog = false
                            }
                            .padding(vertical = AppSpacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = isAuto,
                            onClick = {
                                board.updateSettings { it.copy(imageGenProviderId = null, imageGenModelId = null) }
                                showImageGenModelDialog = false
                            },
                        )
                        Text(
                            stringResource(R.string.board_image_gen_model_auto),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    options.forEach { option ->
                        val selected = settings.imageGenProviderId == option.providerId &&
                            settings.imageGenModelId == option.modelId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    board.updateSettings {
                                        it.copy(
                                            imageGenProviderId = option.providerId,
                                            imageGenModelId = option.modelId,
                                        )
                                    }
                                    showImageGenModelDialog = false
                                }
                                .padding(vertical = AppSpacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = selected,
                                onClick = {
                                    board.updateSettings {
                                        it.copy(
                                            imageGenProviderId = option.providerId,
                                            imageGenModelId = option.modelId,
                                        )
                                    }
                                    showImageGenModelDialog = false
                                },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    option.displayName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${option.providerName} · ${option.modelId}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showImageGenModelDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
    if (confirmUnbind && binding?.boardId == view.board.id) {
        val assistantDefault by remember(board.assistantId) {
            repository.observeAssistantBinding(board.assistantId.toString())
        }.collectAsState(null)
        val appScope: AppScope = koinInject()
        val toaster = LocalToaster.current
        val failed = stringResource(R.string.board_detach_failed)
        var detaching by remember { mutableStateOf(false) }
        fun detach(keep: Boolean) {
            detaching = true
            val newName = name.trim().takeIf { it.isNotEmpty() && it != view.board.name }
            val newInstructions = instructions.takeIf { it != settings.instructions }
            appScope.launch {
                try {
                    if (keep) repository.keepAndUnbind(conversationId, view.board.id, newName, newInstructions)
                    else repository.unbindConversation(conversationId, view.board.id)
                    if (board.conversationId.toString() == conversationId && board.sheet == BoardSheet.SETTINGS) {
                        board.sheet = null
                        board.resetSheet()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    detaching = false
                    toaster.show(failed, type = ToastType.Error)
                }
            }
        }
        AlertDialog(
            onDismissRequest = { if (!detaching) confirmUnbind = false },
            title = { Text(detachLabel) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                    Text(stringResource(if (singleUse) R.string.board_unbind_deletes else R.string.board_unbind_keeps))
                    if (assistantDefault != null) Text(stringResource(R.string.board_detach_fallback))
                    if (singleUse) {
                        TextButton(onClick = { detach(keep = true) }, enabled = !detaching) {
                            Text(stringResource(R.string.board_keep_and_unbind))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { detach(keep = !singleUse) }, enabled = !detaching) {
                    Text(detachLabel, color = if (singleUse) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmUnbind = false }, enabled = !detaching) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun BoardExportSheet(
    onDismiss: () -> Unit,
    onPng: () -> Unit,
    onHtml: () -> Unit,
    onPack: (Boolean, Boolean, Boolean) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var theme by remember { mutableStateOf(true) }
    var state by remember { mutableStateOf(true) }
    var guide by remember { mutableStateOf(true) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = AppSpacing.sm).padding(bottom = AppSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SheetTitle(stringResource(R.string.board_export_menu_title))
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            }
            CardGroup {
                item(
                    onClick = { onDismiss(); onPng() },
                    supportingContent = { Text(stringResource(R.string.board_export_png_desc)) },
                ) { Text(stringResource(R.string.board_export_png)) }
                item(
                    onClick = { onDismiss(); onHtml() },
                    supportingContent = { Text(stringResource(R.string.board_export_html_desc)) },
                ) { Text(stringResource(R.string.board_export_html)) }
                item(
                    onClick = { expanded = !expanded },
                    supportingContent = { Text(".rkboard.json") },
                    trailingContent = { Icon(if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01, null) },
                ) { Text(stringResource(R.string.board_export_pack_title)) }
                if (expanded) {
                    switchItem(theme, { theme = it }) { Text(stringResource(R.string.board_export_include_theme)) }
                    switchItem(state, { state = it }) { Text(stringResource(R.string.board_export_include_state)) }
                    switchItem(guide, { guide = it }) { Text(stringResource(R.string.board_export_include_guide)) }
                }
            }
            if (expanded) {
                TextButton(onClick = { onDismiss(); onPack(theme, state, guide) }, modifier = Modifier.align(Alignment.End)) {
                    Text(stringResource(R.string.board_export_pack))
                }
            }
        }
    }
}

private fun ChatBoard.movePanel(panels: List<DisplayPanel>, from: Int, to: Int) {
    val ids = panels.map { it.id }.toMutableList()
    ids.add(to, ids.removeAt(from))
    updateLayout { it.copy(order = ids) }
}

/** What each board update returned, newest first, with "update now" on top. */
@Composable
private fun BoardLogSheet(board: ChatBoard, view: BoardView) {
    val runner: BoardWorker = koinInject()
    val toaster = LocalToaster.current
    val unavailable = stringResource(R.string.board_update_unavailable)
    // Re-read whenever a run ends.
    val entries by produceState(emptyList<BoardLogEntry>(), view.board.id, board.updating) {
        value = runner.readLog(view.board.id)
    }
    var expanded by remember { mutableStateOf<Long?>(null) }
    val listState = rememberLazyListState()
    // A lazy list keeps its first visible row in place, so a new run would land above the viewport.
    LaunchedEffect(entries.firstOrNull()?.startedAt) { listState.scrollToItem(0) }
    ModalBottomSheet(onDismissRequest = { board.sheet = null }) {
        Row(Modifier.fillMaxWidth().padding(end = AppSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { SheetTitle(stringResource(R.string.board_log)) }
            if (board.solo && board.canMaintain && (!view.board.locked || board.updating)) {
                SoloMaintenanceButton(board)
            } else if (board.updating) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            } else if (board.canMaintain) {
                TextButton(
                    enabled = !view.board.locked,
                    onClick = { board.updateNow { toaster.show(unavailable, type = ToastType.Info) } },
                ) {
                    Text(stringResource(R.string.board_update_now))
                }
            }
        }
        if (entries.isEmpty()) {
            Text(
                stringResource(R.string.board_log_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(AppSpacing.sm),
            )
        }
        LazyColumn(Modifier.heightIn(max = 520.dp).padding(bottom = AppSpacing.md), state = listState) {
            items(entries, key = { it.startedAt.toString() + it.replyId }) { entry ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clickable { expanded = if (expanded == entry.startedAt) null else entry.startedAt }
                        .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(entry.startedAt)),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "%.1f s".format(entry.durationMs / 1000f),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        when (entry.outcome) {
                            BoardLogEntry.Outcome.APPLIED -> stringResource(R.string.board_log_applied, entry.ops)
                            BoardLogEntry.Outcome.NO_CHANGE -> stringResource(R.string.board_log_no_change)
                            BoardLogEntry.Outcome.FAILED -> entry.error.ifBlank { stringResource(R.string.board_log_failed) }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = when (entry.outcome) {
                            BoardLogEntry.Outcome.APPLIED -> MaterialTheme.colorScheme.primary
                            BoardLogEntry.Outcome.FAILED -> MaterialTheme.colorScheme.error
                            BoardLogEntry.Outcome.NO_CHANGE -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    val lines = entry.request.lines().filter { it.isNotBlank() } +
                        listOfNotNull(stringResource(R.string.board_log_after_reply).takeIf { entry.afterReply })
                    if (lines.isNotEmpty()) {
                        Text(
                            lines.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = if (expanded == entry.startedAt) Int.MAX_VALUE else 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (expanded == entry.startedAt && entry.output.isNotEmpty()) {
                        SelectionContainer {
                            Text(
                                entry.output,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(top = AppSpacing.xxs),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BoardHistorySheet(board: ChatBoard, view: BoardView) {
    val repository: BoardRepository = koinInject()
    val history by remember(repository, view.board.id) { repository.observeHistory(view.board.id) }
        .collectAsState(initial = emptyList())
    var restoreTarget by remember { mutableStateOf<String?>(null) }
    val conversationId = view.revision?.conversationId
    ModalBottomSheet(onDismissRequest = { board.sheet = null }) {
        SheetTitle(stringResource(R.string.board_history))
        if (history.isEmpty()) {
            Text(
                stringResource(R.string.board_history_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(AppSpacing.sm),
            )
        }
        LazyColumn(Modifier.heightIn(max = 480.dp).padding(bottom = AppSpacing.md)) {
            items(history, key = { it.id }) { revision ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clickable { restoreTarget = revision.id }
                        .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(revision.createdAt)),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            stringResource(sourceLabel(revision.source)) + when {
                                revision.id == view.revision?.id -> " · " + stringResource(R.string.board_history_current)
                                revision.conversationId != null && revision.conversationId != conversationId &&
                                    view.board.boardKind == BoardKind.PERSISTENT -> " · " + stringResource(R.string.board_history_elsewhere)
                                else -> ""
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (revision.note.isNotBlank()) {
                        Text(revision.note, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    restoreTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { restoreTarget = null },
            title = { Text(stringResource(R.string.board_restore)) },
            text = { Text(stringResource(R.string.board_restore_desc)) },
            confirmButton = {
                TextButton(onClick = {
                    board.restore(target)
                    restoreTarget = null
                    board.sheet = null
                }) { Text(stringResource(R.string.confirm)) }
            },
            dismissButton = { TextButton(onClick = { restoreTarget = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

private fun sourceLabel(source: String): Int = when (source) {
    "FORK" -> R.string.board_source_fork
    BoardRevisionSource.AGENT.name -> R.string.board_source_agent
    BoardRevisionSource.MAIN.name -> R.string.board_source_main
    else -> R.string.board_source_user
}

/** Manual editing: state JSON, panels one by one, or a raw op list (e.g. pasted model output). */
@Composable
private fun BoardEditSheet(
    board: ChatBoard,
    view: BoardView,
    onLaunchExport: (fileName: String, json: String) -> Unit,
) {
    var tab by remember { mutableStateOf(0) }
    var editing by remember { mutableStateOf<DisplayPanel?>(null) }
    var adding by remember { mutableStateOf(false) }
    ModalBottomSheet(
        onDismissRequest = { board.sheet = null },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.padding(horizontal = AppSpacing.sm).padding(bottom = AppSpacing.lg)) {
            SheetTitle(stringResource(R.string.board_edit))
            Choice(
                listOf(
                    0 to stringResource(R.string.board_edit_panels),
                    1 to stringResource(R.string.board_edit_state),
                    2 to stringResource(R.string.board_edit_ops),
                    3 to stringResource(R.string.board_edit_images),
                ),
                tab,
            ) { tab = it }
            Spacer(Modifier.size(AppSpacing.xs))
            when (tab) {
                0 -> {
                    view.displayPanels().forEach { panel ->
                        Row(
                            Modifier.fillMaxWidth().clickable { editing = panel }.padding(vertical = AppSpacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(panel.title.ifBlank { panel.id }, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                stringResource(if (panel.type == BoardPanelType.FREE) R.string.board_badge_free else R.string.board_badge_component),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    TextButton(onClick = { adding = true }) { Text(stringResource(R.string.board_add_panel)) }
                }

                1 -> JsonCommitField(
                    initial = JsonInstantPretty.encodeToString(JsonObject.serializer(), view.snapshot.state),
                    onCommit = { text ->
                        val state = JsonInstant.parseToJsonElement(text) as? JsonObject
                            ?: throw BoardOpException("state must be a JSON object")
                        listOf(BoardOp.StateSet(state))
                    },
                    board = board,
                )

                2 -> JsonCommitField(
                    initial = "",
                    onCommit = { text -> BoardOp.parseList(JsonInstant.parseToJsonElement(text)) },
                    board = board,
                    hint = stringResource(R.string.board_edit_ops_hint),
                )

                3 -> BoardImages(view.board.id)
            }
        }
    }
    editing?.let { panel -> PanelEditDialog(panel = panel, board = board, onLaunchExport = onLaunchExport, onDismiss = { editing = null }) }
    if (adding) PanelEditDialog(panel = null, board = board, onLaunchExport = onLaunchExport, onDismiss = { adding = false })
}

/** The board's images (asset:name in panels): add from the picker, copy a name, delete. */
@Composable
private fun BoardImages(boardId: String) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val repository: BoardRepository = koinInject()
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }
    val images by produceState(emptyList<File>(), boardId, version) {
        value = withContext(Dispatchers.IO) { repository.listAssets(boardId) }
    }
    val failed = stringResource(R.string.board_images_failed)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = withContext(Dispatchers.IO) { encodeBoardImage(context, uri) }
            if (bytes == null) toaster.show(failed, type = ToastType.Error)
            else repository.addAsset(boardId, "webp", bytes)
            version++
        }
    }
    Text(
        stringResource(R.string.board_images_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (images.isEmpty()) {
        Text(
            stringResource(R.string.board_images_empty),
            modifier = Modifier.padding(vertical = AppSpacing.sm),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    images.forEach { file ->
        Row(Modifier.fillMaxWidth().padding(vertical = AppSpacing.xxs), verticalAlignment = Alignment.CenterVertically) {
            AsyncImage(
                model = file,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)),
            )
            Text(
                "asset:${file.name}",
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                modifier = Modifier
                    .weight(1f)
                    .clickable {
                        context.writeClipboardText("asset:${file.name}")
                        toaster.show(context.getString(R.string.copied), type = ToastType.Success)
                    }
                    .padding(horizontal = AppSpacing.xs, vertical = AppSpacing.xs),
            )
            IconButton(onClick = { scope.launch { repository.deleteAsset(boardId, file.name); version++ } }) {
                Icon(HugeIcons.Delete02, contentDescription = stringResource(R.string.delete))
            }
        }
    }
    TextButton(onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
        Text(stringResource(R.string.board_images_add))
    }
}

/** Scaled to at most [maxSide] px on the long side, alpha kept, as WebP; null if unreadable. */
private fun encodeBoardImage(context: Context, uri: Uri, maxSide: Int = 1600): ByteArray? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val decoded = context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply {
            inSampleSize = ImageUtils.calculateInSampleSize(bounds, maxSide, maxSide)
        })
    } ?: return null
    val upright = ImageUtils.correctImageOrientation(context, uri, decoded)
    val scale = maxSide.toFloat() / maxOf(upright.width, upright.height)
    val bitmap = if (scale < 1f) {
        upright.scale((upright.width * scale).toInt().coerceAtLeast(1), (upright.height * scale).toInt().coerceAtLeast(1))
    } else upright
    val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY
    else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
    ByteArrayOutputStream().use { out ->
        bitmap.compress(format, 85, out)
        out.toByteArray()
    }
}.getOrNull()

@Composable
private fun JsonCommitField(
    initial: String,
    onCommit: (String) -> List<BoardOp>,
    board: ChatBoard,
    hint: String? = null,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    var error by remember { mutableStateOf<String?>(null) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it; error = null },
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        placeholder = hint?.let { { Text(it) } },
        isError = error != null,
        supportingText = error?.let { { Text(it) } },
        minLines = 8,
        maxLines = 18,
        modifier = Modifier.fillMaxWidth(),
    )
    TextButton(onClick = {
        try {
            board.commit(onCommit(text)) { board.sheet = null }
        } catch (e: Exception) {
            error = e.message
        }
    }) { Text(stringResource(R.string.board_apply)) }
}

@Composable
private fun PanelEditDialog(
    panel: DisplayPanel?,
    board: ChatBoard,
    onLaunchExport: (fileName: String, json: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var title by remember { mutableStateOf(panel?.title.orEmpty()) }
    var type by remember { mutableStateOf(panel?.type ?: BoardPanelType.FREE) }
    var content by remember { mutableStateOf(panel?.content.orEmpty()) }
    var dock by remember { mutableStateOf(panel?.dock.orEmpty()) }
    var dockOnly by remember { mutableStateOf(panel?.dockOnly ?: false) }
    var tray by remember { mutableStateOf(panel?.tray ?: false) }
    var userLocked by remember { mutableStateOf(panel?.userLocked ?: false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (panel == null) R.string.board_add_panel else R.string.board_edit_panel)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                OutlinedTextField(title, { title = it }, label = { Text(stringResource(R.string.board_panel_title)) }, singleLine = true)
                Choice(
                    listOf(
                        BoardPanelType.COMPONENT to stringResource(R.string.board_badge_component),
                        BoardPanelType.FREE to stringResource(R.string.board_badge_free),
                    ),
                    type,
                ) { type = it }
                OutlinedTextField(
                    content,
                    { content = it },
                    label = { Text(stringResource(R.string.board_panel_content)) },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    minLines = 6,
                    maxLines = 14,
                )
                OutlinedTextField(
                    dock,
                    { dock = it },
                    label = { Text(stringResource(R.string.board_panel_dock)) },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    minLines = 2,
                    maxLines = 6,
                )
                CardGroup {
                    switchItem(dockOnly, { dockOnly = it }) {
                        Text(stringResource(R.string.board_panel_dock_only))
                    }
                    switchItem(tray, { tray = it }) {
                        Text(stringResource(R.string.board_panel_tray))
                    }
                    switchItem(
                        userLocked,
                        { userLocked = it },
                        supportingContent = { Text(stringResource(R.string.board_panel_user_locked_desc)) },
                    ) {
                        Text(stringResource(R.string.board_panel_user_locked))
                    }
                }
                if (panel != null) {
                    val snapshotPanel = board.view?.snapshot?.panels?.firstOrNull { it.id == panel.id }
                    val terrainLocked = remember(snapshotPanel, board.view?.blobs) {
                        val blobs = board.view?.blobs ?: emptyMap()
                        snapshotPanel != null && BoardMap.hasTerrainLockedMap(snapshotPanel, blobs::get)
                    }
                    if (terrainLocked) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(R.string.board_panel_terrain_locked_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }
                    TextButton(
                        onClick = {
                            val json = BoardPackCodec.exportPanel(
                                panelId = panel.id,
                                title = title.ifBlank { panel.id },
                                type = type,
                                content = content,
                                dock = dock.takeIf { it.isNotBlank() },
                                pinned = panel.pinned,
                                collapsed = panel.collapsed,
                                background = panel.background,
                                bare = panel.bare,
                                dockOnly = dockOnly,
                                tray = tray,
                            )
                            onLaunchExport(safeExportFileName(title.ifBlank { panel.id }), json)
                        },
                    ) { Text(stringResource(R.string.board_export_panel_preset)) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val op = if (panel == null) {
                    BoardOp.PanelAdd(
                        id = "p" + Uuid.random().toString().take(8),
                        title = title,
                        type = type,
                        content = content,
                        dock = dock.takeIf { it.isNotBlank() },
                        index = null,
                        pinned = dockOnly,
                        collapsed = false,
                        background = false,
                        bare = false,
                        dockOnly = dockOnly,
                        tray = tray,
                        userLocked = userLocked,
                    )
                } else {
                    BoardOp.PanelSet(
                        id = panel.id,
                        title = title,
                        type = type,
                        content = content,
                        dock = dock,
                        dockOnly = dockOnly,
                        tray = tray,
                        userLocked = userLocked,
                    )
                }
                board.commit(listOf(op))
                onDismiss()
            }) { Text(stringResource(R.string.board_apply)) }
        },
        dismissButton = {
            Row {
                if (panel != null) {
                    TextButton(onClick = {
                        board.commit(listOf(BoardOp.PanelRemove(panel.id)))
                        onDismiss()
                    }) { Text(stringResource(R.string.delete)) }
                }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            }
        },
    )
}

private fun collectReachableInlineAssets(
    repository: BoardRepository,
    boardId: String,
    reachableNames: Set<String>,
): Pair<Map<String, String>, List<String>> {
    val result = linkedMapOf<String, String>()
    val missing = mutableListOf<String>()
    for (name in reachableNames.sorted()) {
        val file = repository.assetFile(boardId, name)
        if (file == null || !file.isFile) {
            missing += name
            continue
        }
        val mime = when (file.extension.lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "svg" -> "image/svg+xml"
            else -> continue
        }
        val len = file.length()
        if (len <= 0L || len > BoardPackCodec.MAX_SINGLE_ASSET_BYTES) continue
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
        val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
        result[name] = "data:$mime;base64,$encoded"
    }
    return result to missing
}

private fun collectBoardExportAssets(repository: BoardRepository, boardId: String): Map<String, String> {
    val result = linkedMapOf<String, String>()
    var totalBytes = 0L
    for (file in repository.listAssets(boardId)) {
        val ext = file.extension.lowercase()
        val mime = when (ext) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> continue
        }
        val len = file.length()
        if (len <= 0L || len > BoardPackCodec.MAX_SINGLE_ASSET_BYTES) continue
        if (totalBytes + len > BoardPackCodec.MAX_TOTAL_ASSETS_BYTES) break
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
        totalBytes += bytes.size
        val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
        result[file.name] = "data:$mime;base64,$encoded"
    }
    return result
}

/** WYSIWYG preview of the exact `<board>` block the main model will receive on the next user message. */
@Composable
private fun PreviewPill(text: String, highlighted: Boolean) {
    Surface(
        shape = CircleShape,
        color = if (highlighted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (highlighted) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

internal data class EntityMapActions(
    val showLocate: Boolean,
    val childMapTarget: BoardMapTarget?,
)

internal fun resolveEntityMapActions(
    snapshot: BoardSnapshot,
    blobs: Map<String, String>,
    fogFilteredState: JsonObject,
    revealHidden: Boolean,
    entityId: String,
    entity: JsonObject,
    fromPanelId: String?,
): EntityMapActions {
    var hasRawV2Marker = false
    var hasVisibleV2Marker = false
    val bodyMapLayersByPanel = linkedMapOf<String, LinkedHashSet<String>>()

    for (panel in snapshot.panels) {
        if (panel.type != BoardPanelType.COMPONENT) continue
        for (loc in BoardMap.walkPanelV2Maps(panel, blobs::get)) {
            if (!hasRawV2Marker) {
                hasRawV2Marker = BoardMap.markers(loc.node, panel.id, snapshot.state).any { m ->
                    m.str("entityId") == entityId || m.str("id") == entityId
                }
            }
            if (!hasVisibleV2Marker) {
                hasVisibleV2Marker = BoardMap.markers(loc.node, panel.id, fogFilteredState).any { m ->
                    m.str("entityId") == entityId || m.str("id") == entityId
                }
            }
            if (!loc.inDock) {
                val ids = bodyMapLayersByPanel.getOrPut(panel.id) { linkedSetOf() }
                BoardMap.layers(loc.node).mapNotNullTo(ids) { layer ->
                    (layer["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                }
            }
        }
    }

    val allMarkersFogged = !revealHidden && hasRawV2Marker && !hasVisibleV2Marker
    val showLocate = !allMarkersFogged

    var childTarget: BoardMapTarget? = null
    if (!allMarkersFogged) {
        val rawChild = entity["childMap"]
        val declaredPanelId: String?
        val declaredLayerId: String?
        when (rawChild) {
            is JsonPrimitive -> {
                declaredPanelId = null
                declaredLayerId = rawChild.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }
            is JsonObject -> {
                declaredPanelId = (rawChild["panelId"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                declaredLayerId = (rawChild["layerId"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }
            else -> {
                declaredPanelId = null
                declaredLayerId = null
            }
        }
        if (declaredPanelId != null) {
            val panelLayers = bodyMapLayersByPanel[declaredPanelId]
            if (panelLayers != null && panelLayers.isNotEmpty()) {
                val resolvedLayer = when {
                    declaredLayerId == null -> panelLayers.first()
                    declaredLayerId in panelLayers -> declaredLayerId
                    else -> null
                }
                if (resolvedLayer != null) {
                    childTarget = BoardMapTarget(declaredPanelId, resolvedLayer)
                }
            }
        } else if (declaredLayerId != null) {
            val preferred = fromPanelId?.takeIf { bodyMapLayersByPanel[it]?.contains(declaredLayerId) == true }
            val resolvedPanel = preferred ?: bodyMapLayersByPanel.entries.firstOrNull { declaredLayerId in it.value }?.key
            if (resolvedPanel != null) {
                childTarget = BoardMapTarget(resolvedPanel, declaredLayerId)
            }
        }
    }
    return EntityMapActions(showLocate = showLocate, childMapTarget = childTarget)
}

/** Native Compose entity dossier overlay, immune to 54dp dock clipping and respecting anti-spoiler filtering. */
@Composable
fun BoardEntityDossierSheet(board: ChatBoard) {
    val entityId = board.activeEntityId ?: return
    val view = board.view ?: return
    val repository: BoardRepository = koinInject()
    val filteredState = remember(view.snapshot, view.blobs, view.settings.revealHidden) {
        val filtered = BoardStateFilter.filterForViewer(
            state = view.snapshot.state,
            revealHidden = view.settings.revealHidden,
            emitRedactedFlags = true,
        )
        BoardMap.fogFilterState(
            snapshot = view.snapshot,
            blobs = view.blobs,
            state = filtered.state,
            revealHidden = view.settings.revealHidden,
            omittedEntityIds = filtered.omittedEntityIds,
        )
    }
    val entities = filteredState["_entities"] as? JsonObject
    val entity = entities?.get(entityId) as? JsonObject
    val relations = remember(filteredState, entityId) {
        (filteredState["_relations"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.filter { rel ->
            val from = (rel["from"] as? JsonPrimitive)?.contentOrNull
            val to = (rel["to"] as? JsonPrimitive)?.contentOrNull
            from == entityId || to == entityId
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            board.activeEntityId = null
            board.activeEntityFromPanelId = null
        },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AppSpacing.sm)
                .padding(bottom = AppSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.sm),
        ) {
            if (entity == null) {
                SheetTitle(entityId)
                Text(
                    stringResource(R.string.board_entity_not_found),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = AppSpacing.xs),
                )
            } else {
                val name = entity.str("name").ifBlank { entityId }
                val subtitle = entity.str("subtitle").ifBlank { entity.str("role").ifBlank { entity.str("title") } }
                val kind = entity.str("kind")
                val group = entity.str("group").ifBlank { entity.str("faction") }
                val status = entity.str("status")
                val summary = entity.str("summary").ifBlank { entity.str("desc").ifBlank { entity.str("description") } }
                val avatarRaw = entity.str("avatar").ifBlank { entity.str("portrait").ifBlank { entity.str("image") } }
                val avatarModel = remember(view.board.id, avatarRaw) {
                    resolveSafeBoardImageModel(repository, view.board.id, avatarRaw)
                }
                val tags = (entity["tags"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                val meters = (entity["meters"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                val fields = (entity["fields"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                val attrs = (entity["attrs"] as? JsonObject) ?: (entity["stats"] as? JsonObject)
                val redacted = (entity["_redacted"] as? JsonPrimitive)?.booleanOrNull == true
                val hiddenText = if (view.settings.revealHidden) {
                    val h = entity["hidden"] ?: entity["secret"]
                    when (h) {
                        is JsonPrimitive -> h.contentOrNull.orEmpty()
                        null -> ""
                        else -> JsonInstantPretty.encodeToString(JsonElement.serializer(), h)
                    }
                } else ""

                Row(
                    Modifier.fillMaxWidth().padding(horizontal = AppSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AppSpacing.sm),
                ) {
                    if (avatarModel != null) {
                        AsyncImage(
                            model = avatarModel,
                            contentDescription = name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(56.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    board.activeLightbox = BoardLightboxRequest(
                                        src = avatarRaw,
                                        caption = name,
                                        meta = subtitle,
                                        entityId = entityId,
                                    )
                                },
                        )
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        if (subtitle.isNotBlank()) {
                            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (kind.isNotBlank() || group.isNotBlank() || status.isNotBlank()) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (kind.isNotBlank()) PreviewPill(kind, highlighted = false)
                                if (group.isNotBlank()) PreviewPill(group, highlighted = false)
                                if (status.isNotBlank()) PreviewPill(status, highlighted = true)
                            }
                        }
                    }
                }

                if (summary.isNotBlank()) {
                    Text(
                        summary,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = AppSpacing.xs),
                    )
                }

                if (tags.isNotEmpty()) {
                    FlowRow(
                        Modifier.fillMaxWidth().padding(horizontal = AppSpacing.xs),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        tags.forEach { tag -> PreviewPill(tag, highlighted = false) }
                    }
                }

                if (meters.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(AppSpacing.sm), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            meters.forEach { m ->
                                val label = m.str("label").ifBlank { m.str("name") }
                                val value = (m["value"] as? JsonPrimitive)?.doubleOrNull
                                val max = (m["max"] as? JsonPrimitive)?.doubleOrNull
                                val unit = m.str("unit")
                                val barColor = BoardSafeCss.parseHexArgb(m.str("color"))?.let(::Color) ?: MaterialTheme.colorScheme.primary
                                val ratio = if (value != null && max != null && max > 0.0) (value / max).toFloat().coerceIn(0f, 1f) else null
                                val valueText = buildString {
                                    if (value != null) {
                                        append(if (value % 1.0 == 0.0) value.toLong().toString() else "%.1f".format(value))
                                        if (max != null && max > 0.0) {
                                            append(" / ")
                                            append(if (max % 1.0 == 0.0) max.toLong().toString() else "%.1f".format(max))
                                        }
                                        if (unit.isNotBlank()) append(" $unit")
                                    } else {
                                        append(m.str("text"))
                                    }
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            label,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(valueText, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                    }
                                    if (ratio != null) {
                                        Box(
                                            Modifier
                                                .fillMaxWidth()
                                                .height(6.dp)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                                        ) {
                                            Box(
                                                Modifier
                                                    .fillMaxWidth(ratio)
                                                    .height(6.dp)
                                                    .clip(CircleShape)
                                                    .background(barColor),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                val combinedFields = buildList {
                    fields.forEach { f ->
                        val k = f.str("label").ifBlank { f.str("key") }
                        val vEl = f["value"]
                        val v = when (vEl) {
                            is JsonPrimitive -> vEl.contentOrNull.orEmpty()
                            null -> f.str("text")
                            else -> vEl.toString()
                        }
                        if (k.isNotBlank() || v.isNotBlank()) add(k to v)
                    }
                    attrs?.entries?.forEach { (k, v) ->
                        val vStr = when (v) {
                            is JsonPrimitive -> v.contentOrNull.orEmpty()
                            else -> v.toString()
                        }
                        add(k to vStr)
                    }
                }

                if (combinedFields.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(AppSpacing.sm), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            combinedFields.forEach { (k, v) ->
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        k,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        v,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }
                    }
                }

                if (relations.isNotEmpty()) {
                    Text(
                        stringResource(R.string.board_entity_relations),
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(horizontal = AppSpacing.xs),
                    )
                    FlowRow(
                        Modifier.fillMaxWidth().padding(horizontal = AppSpacing.xs),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        relations.forEach { rel ->
                            val from = rel.str("from")
                            val to = rel.str("to")
                            val targetId = if (from == entityId) to else from
                            val targetName = (entities[targetId] as? JsonObject)?.str("name")?.ifBlank { targetId } ?: targetId
                            val relLabel = rel.str("label").ifBlank { rel.str("type") }
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .clickable { if (targetId.isNotBlank()) board.activeEntityId = targetId },
                            ) {
                                Text(
                                    text = if (relLabel.isNotBlank()) "$targetName · $relLabel" else targetName,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }
                }

                if (hiddenText.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(AppSpacing.sm), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                stringResource(R.string.board_entity_hidden_section),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                            SelectionContainer {
                                Text(
                                    hiddenText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                            }
                        }
                    }
                } else if (redacted) {
                    PreviewPill(stringResource(R.string.board_label_redacted), highlighted = false)
                }

                val mapActions = remember(
                    view.snapshot,
                    view.blobs,
                    filteredState,
                    view.settings.revealHidden,
                    entityId,
                    entity,
                    board.activeEntityFromPanelId,
                ) {
                    resolveEntityMapActions(
                        snapshot = view.snapshot,
                        blobs = view.blobs,
                        fogFilteredState = filteredState,
                        revealHidden = view.settings.revealHidden,
                        entityId = entityId,
                        entity = entity,
                        fromPanelId = board.activeEntityFromPanelId,
                    )
                }
                if (mapActions.showLocate || mapActions.childMapTarget != null) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (mapActions.showLocate) {
                            TextButton(onClick = {
                                board.pendingLocateEntityId = entityId
                                board.activeEntityId = null
                                board.activeEntityFromPanelId = null
                                if (!board.focusOpen) board.open()
                            }) { Text(stringResource(R.string.board_entity_locate)) }
                        }
                        mapActions.childMapTarget?.let { target ->
                            TextButton(onClick = {
                                if (board.floatPanelId != null && target.panelId != null && board.floatPanelId != target.panelId) {
                                    board.floatPanelId = null
                                }
                                board.pendingMapTarget = target
                                board.activeEntityId = null
                                board.activeEntityFromPanelId = null
                                if (!board.focusOpen) board.open()
                            }) { Text(stringResource(R.string.board_entity_enter_map)) }
                        }
                    }
                }
            }
        }
    }
}

/** Full-screen local image lightbox for `asset:<name>` and safe raster base64 data URIs. */
@Composable
fun BoardLightboxDialog(board: ChatBoard) {
    val req = board.activeLightbox ?: return
    val view = board.view ?: return
    val repository: BoardRepository = koinInject()
    val model = remember(view.board.id, req.src) {
        resolveSafeBoardImageModel(repository, view.board.id, req.src)
    }

    Dialog(
        onDismissRequest = { board.activeLightbox = null },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.92f))
                .systemBarsPadding()
                .clickable { board.activeLightbox = null },
        ) {
            IconButton(
                onClick = { board.activeLightbox = null },
                modifier = Modifier.align(Alignment.TopEnd).padding(AppSpacing.sm),
            ) {
                Icon(
                    HugeIcons.Cancel01,
                    contentDescription = stringResource(R.string.board_close),
                    tint = Color.White,
                )
            }
            Column(
                Modifier
                    .align(Alignment.Center)
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.md, vertical = AppSpacing.lg),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(AppSpacing.sm),
            ) {
                if (model != null) {
                    AsyncImage(
                        model = model,
                        contentDescription = req.caption,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp, max = 520.dp)
                            .clip(RoundedCornerShape(12.dp)),
                    )
                } else {
                    Text(
                        stringResource(R.string.board_lightbox_load_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.8f),
                    )
                }
                if (req.caption.isNotBlank()) {
                    Text(
                        req.caption,
                        style = MaterialTheme.typography.titleSmall,
                        color = Color.White,
                    )
                }
                if (req.meta.isNotBlank()) {
                    Text(
                        req.meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.72f),
                    )
                }
                if (req.entityId.isNotBlank()) {
                    TextButton(onClick = {
                        val target = req.entityId
                        board.activeLightbox = null
                        board.activeEntityId = target
                    }) {
                        Text(stringResource(R.string.board_lightbox_open_entity), color = Color.White)
                    }
                }
            }
        }
    }
}

private fun JsonObject.str(key: String): String =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()

private fun resolveSafeBoardImageModel(repository: BoardRepository, boardId: String, rawSrc: String): Any? {
    val src = rawSrc.trim()
    if (src.isEmpty()) return null
    if (src.startsWith("asset:")) {
        val name = src.removePrefix("asset:").trim()
        return repository.assetFile(boardId, name)
    }
    val match = SAFE_DATA_IMAGE_BASE64.matchEntire(src) ?: return null
    return runCatching { Base64.decode(match.groupValues[2], Base64.DEFAULT) }.getOrNull()
}

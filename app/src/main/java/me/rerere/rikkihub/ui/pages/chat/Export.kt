package me.rerere.rikkihub.ui.pages.chat

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.navigation3.runtime.NavKey
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.crossfade
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.displayTextOf
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Book02
import me.rerere.hugeicons.stroke.Book04
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.Earth
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Share04
import me.rerere.hugeicons.stroke.Wrench01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.MemoryToolNames
import me.rerere.rikkihub.data.ai.tools.resolveBuiltinToolId
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.displayModelOrNull
import me.rerere.rikkihub.data.cli.displayProviderAvatarOrNull
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.fonts.FontDownloadService
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.ui.components.charts.ChartCard
import me.rerere.rikkihub.ui.components.message.ChatMessageServerToolStep
import me.rerere.rikkihub.ui.components.message.CompactReasoningSummaryList
import me.rerere.rikkihub.ui.components.message.MessagePartBlock
import me.rerere.rikkihub.ui.components.message.ThinkingStep
import me.rerere.rikkihub.ui.components.message.groupMessageParts
import me.rerere.rikkihub.ui.components.message.tools.memoryToolTitle
import me.rerere.rikkihub.ui.components.richtext.DiffView
import me.rerere.rikkihub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkihub.ui.components.ui.AutoAIIcon
import me.rerere.rikkihub.ui.components.ui.BitmapComposer
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.ChainOfThought
import me.rerere.rikkihub.ui.components.ui.ChainOfThoughtScope
import me.rerere.rikkihub.ui.components.ui.CompactListItem
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.LocalExportContext
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedCard
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.ChatFontProvider
import me.rerere.rikkihub.ui.theme.LocalChatFontFamily
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import me.rerere.rikkihub.ui.theme.preloadChatFontFamily
import me.rerere.rikkihub.ui.theme.rememberChatFontFamily
import me.rerere.rikkihub.utils.appTempFolder
import me.rerere.rikkihub.utils.getActivity
import me.rerere.rikkihub.utils.jsonPrimitiveOrNull
import me.rerere.rikkihub.utils.toLocalString
import org.koin.compose.koinInject
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.OutputStream
import java.time.LocalDateTime
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

private enum class ChatExportFormat(
    val extension: String,
    val mimeType: String,
) {
    Markdown("md", "text/markdown"),
    Image("png", "image/png"),
}

private enum class ChatExportAction { Save, Share }

@Composable
fun ChatExportSheet(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    onExported: () -> Unit,
    conversation: Conversation,
    selectedMessages: List<UIMessage>
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val settings = LocalSettings.current
    val fontDownloads: FontDownloadService = koinInject()
    var imageExportOptions by remember { mutableStateOf(ImageExportOptions()) }
    var format by rememberSaveable { mutableStateOf(ChatExportFormat.Markdown) }
    var exporting by remember { mutableStateOf<ChatExportAction?>(null) }
    var exportJob by remember { mutableStateOf<Job?>(null) }
    // 另存为面板打开期间弹窗已关闭且界面可能重建，待写入的临时文件路径与 launcher 必须注册在页面级（弹窗外）
    var pendingSavePath by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingSaveLaunchedAt by rememberSaveable { mutableStateOf<Long?>(null) }
    val latestOnExported by rememberUpdatedState(onExported)
    val exportFailureMessage = stringResource(R.string.chat_page_export_failed)

    LaunchedEffect(visible) {
        if (!visible) {
            exportJob?.cancel()
        }
    }

    fun onSaveDocumentResult(uri: Uri?) {
        val source = pendingSavePath?.let(::File) ?: return
        val launchedAt = pendingSaveLaunchedAt
        pendingSavePath = null
        pendingSaveLaunchedAt = null
        if (uri == null) {
            deleteTempExportFile(context, source)
            return
        }
        scope.launch {
            performConversationExport(
                export = {
                    withContext(Dispatchers.IO) {
                        val createdEmptyDocument = isNewlyCreatedEmptyDocument(context, uri, launchedAt)
                        var succeeded = false
                        try {
                            check(source.exists() && source.length() > 0L) { "Export file is missing or empty" }
                            context.contentResolver.openTruncatedOutputStream(uri).use { out ->
                                source.inputStream().use { input -> input.copyTo(out) }
                                out.flush()
                            }
                            succeeded = true
                        } finally {
                            deleteTempExportFile(context, source)
                            if (!succeeded && createdEmptyDocument) {
                                runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                            }
                        }
                    }
                },
                onSuccess = {
                    val displayName = uri.displayName(context) ?: source.name
                    toaster.show(
                        context.getString(R.string.chat_page_export_success, displayName),
                        type = ToastType.Success,
                    )
                    latestOnExported()
                },
                onFailure = {
                    it.printStackTrace()
                    toaster.show(exportFailureMessage, type = ToastType.Error)
                },
            )
        }
    }

    // CreateDocument 的 MIME 类型在构造时确定，每种格式注册一个页面级 launcher
    val saveMarkdownLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ChatExportFormat.Markdown.mimeType)
    ) { onSaveDocumentResult(it) }
    val saveImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ChatExportFormat.Image.mimeType)
    ) { onSaveDocumentResult(it) }

    fun startExport(action: ChatExportAction) {
        if (exporting != null) return
        val messages = selectedMessages.toList()
        val options = imageExportOptions
        val exportFormat = format
        exporting = action
        exportJob = scope.launch {
            var generatedFile: File? = null
            try {
                performConversationExport(
                    export = {
                        generatedFile = when (exportFormat) {
                            ChatExportFormat.Markdown -> writeMarkdownExport(
                                context = context,
                                conversation = conversation,
                                messages = messages,
                                options = options,
                            )
                            ChatExportFormat.Image -> writeImageExport(
                                context = context,
                                scope = scope,
                                density = density,
                                conversation = conversation,
                                messages = messages,
                                settings = settings,
                                fontDownloads = fontDownloads,
                                options = options,
                            )
                        }
                    },
                    onSuccess = {
                        val file = generatedFile ?: return@performConversationExport
                        if (!isActive) {
                            generatedFile = null
                            deleteTempExportFile(context, file)
                            return@performConversationExport
                        }
                        generatedFile = null
                        exporting = null
                        exportJob = null
                        onDismissRequest()
                        when (action) {
                            ChatExportAction.Save -> {
                                pendingSavePath?.let { deleteTempExportFile(context, File(it)) }
                                pendingSavePath = file.path
                                pendingSaveLaunchedAt = System.currentTimeMillis()
                                try {
                                    when (exportFormat) {
                                        ChatExportFormat.Markdown -> saveMarkdownLauncher.launch(file.name)
                                        ChatExportFormat.Image -> saveImageLauncher.launch(file.name)
                                    }
                                } catch (e: ActivityNotFoundException) {
                                    pendingSavePath = null
                                    pendingSaveLaunchedAt = null
                                    deleteTempExportFile(context, file)
                                    e.printStackTrace()
                                    toaster.show(exportFailureMessage, type = ToastType.Error)
                                } catch (e: SecurityException) {
                                    pendingSavePath = null
                                    pendingSaveLaunchedAt = null
                                    deleteTempExportFile(context, file)
                                    e.printStackTrace()
                                    toaster.show(exportFailureMessage, type = ToastType.Error)
                                }
                            }
                            ChatExportAction.Share -> {
                                try {
                                    val uri = FileProvider.getUriForFile(
                                        context,
                                        "${context.packageName}.fileprovider",
                                        file,
                                    )
                                    context.startActivity(
                                        Intent.createChooser(
                                            shareIntent(uri, exportFormat.mimeType),
                                            context.getString(R.string.chat_page_export_share_via),
                                        )
                                    )
                                    latestOnExported()
                                } catch (e: ActivityNotFoundException) {
                                    deleteTempExportFile(context, file)
                                    e.printStackTrace()
                                    toaster.show(exportFailureMessage, type = ToastType.Error)
                                } catch (e: SecurityException) {
                                    deleteTempExportFile(context, file)
                                    e.printStackTrace()
                                    toaster.show(exportFailureMessage, type = ToastType.Error)
                                } catch (e: IllegalArgumentException) {
                                    deleteTempExportFile(context, file)
                                    e.printStackTrace()
                                    toaster.show(exportFailureMessage, type = ToastType.Error)
                                }
                            }
                        }
                    },
                    onFailure = {
                        it.printStackTrace()
                        toaster.show(exportFailureMessage, type = ToastType.Error)
                    },
                )
            } catch (e: CancellationException) {
                generatedFile?.let { deleteTempExportFile(context, it) }
                throw e
            } finally {
                if (exportJob === coroutineContext[Job]) {
                    exportJob = null
                    exporting = null
                }
            }
        }
    }

    if (visible) {
        val pictureReasoning = selectedMessages.any { message ->
            message.parts.any { it is UIMessagePart.Reasoning && it.reasoning.isNotBlank() }
        }
        val hasReasoning = pictureReasoning || selectedMessages.any { message ->
            message.parts.any { part ->
                part is UIMessagePart.Tool && part.output.any { it is UIMessagePart.Reasoning && it.reasoning.isNotBlank() }
            }
        }
        ModalBottomSheet(
            onDismissRequest = {
                exportJob?.cancel()
                onDismissRequest()
            },
            sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.chat_page_export_format) + " · " + stringResource(R.string.share_count, selectedMessages.size),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ConnectedChoiceButtons(
                        options = ChatExportFormat.entries,
                        selected = format,
                        onSelect = { if (exporting == null) format = it },
                    ) { option, selected ->
                        ConnectedChoiceLabel(
                            text = when (option) {
                                ChatExportFormat.Markdown -> stringResource(R.string.chat_page_export_markdown)
                                ChatExportFormat.Image -> stringResource(R.string.media_kind_image)
                            },
                            selected = selected,
                            icon = when (option) {
                                ChatExportFormat.Markdown -> HugeIcons.File02
                                ChatExportFormat.Image -> HugeIcons.Image02
                            },
                        )
                    }
                    Text(
                        text = when (format) {
                            ChatExportFormat.Markdown -> stringResource(R.string.chat_page_export_markdown_desc)
                            ChatExportFormat.Image -> stringResource(R.string.chat_page_export_image_desc)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }

                if (hasReasoning) OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    CompactListItem(
                        headlineContent = { Text(stringResource(R.string.chat_page_export_include_reasoning)) },
                        trailingContent = {
                            Switch(
                                checked = imageExportOptions.includeReasoning,
                                enabled = exporting == null,
                                onCheckedChange = {
                                    imageExportOptions = imageExportOptions.copy(includeReasoning = it)
                                }
                            )
                        }
                    )
                    if (format == ChatExportFormat.Image && pictureReasoning && imageExportOptions.includeReasoning) {
                        HorizontalDivider()

                        CompactListItem(
                            headlineContent = { Text(stringResource(R.string.chat_page_export_image_expand_reasoning)) },
                            trailingContent = {
                                Switch(
                                    checked = imageExportOptions.expandReasoning,
                                    enabled = imageExportOptions.includeReasoning && exporting == null,
                                    onCheckedChange = {
                                        imageExportOptions = imageExportOptions.copy(expandReasoning = it)
                                    }
                                )
                            }
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ChatExportButton(
                        text = stringResource(R.string.common_save),
                        icon = HugeIcons.Download04,
                        loading = exporting == ChatExportAction.Save,
                        enabled = exporting == null,
                        tonal = true,
                        onClick = { startExport(ChatExportAction.Save) },
                        modifier = Modifier.weight(1f),
                    )
                    ChatExportButton(
                        text = stringResource(R.string.export_share),
                        icon = HugeIcons.Share04,
                        loading = exporting == ChatExportAction.Share,
                        enabled = exporting == null,
                        tonal = false,
                        onClick = { startExport(ChatExportAction.Share) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatExportButton(
    text: String,
    icon: ImageVector,
    loading: Boolean,
    enabled: Boolean,
    tonal: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val content: @Composable RowScope.() -> Unit = {
        if (loading) {
            LoadingIndicator(modifier = Modifier.size(ButtonDefaults.IconSize))
        } else {
            Icon(icon, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
        }
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    val buttonModifier = modifier.heightIn(min = 44.dp)
    if (tonal) {
        FilledTonalButton(
            onClick = onClick,
            enabled = enabled,
            modifier = buttonModifier,
            content = content,
        )
    } else {
        Button(
            onClick = onClick,
            enabled = enabled,
            modifier = buttonModifier,
            content = content,
        )
    }
}

private fun exportFileName(format: ChatExportFormat): String {
    val time = LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
    return "chat-export-$time.${format.extension}"
}

private fun Uri.displayName(context: Context): String? = runCatching {
    context.contentResolver.query(this, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull()

private fun deleteTempExportFile(context: Context, file: File) {
    runCatching {
        val tempDir = context.appTempFolder.canonicalFile
        val target = file.canonicalFile
        if (target.isFile && target.parentFile == tempDir) {
            target.delete()
        }
    }
}

private fun ContentResolver.openTruncatedOutputStream(uri: Uri): OutputStream =
    try {
        openOutputStream(uri, "wt")
    } catch (_: IllegalArgumentException) {
        openOutputStream(uri, "w")
    } catch (_: UnsupportedOperationException) {
        openOutputStream(uri, "w")
    } ?: throw FileNotFoundException("Cannot open $uri")

/** 仅当 uri 可证实为本次 CreateDocument 新建的 0 字节文档时才返回 true，严禁误删已有用户文件。 */
private fun isNewlyCreatedEmptyDocument(
    context: Context,
    uri: Uri,
    launchedAtMs: Long?,
): Boolean {
    if (launchedAtMs == null || !DocumentsContract.isDocumentUri(context, uri)) return false
    return runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED),
            null,
            null,
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use false
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            val modifiedIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            if (sizeIndex < 0 || cursor.isNull(sizeIndex)) return@use false
            if (cursor.getLong(sizeIndex) != 0L) return@use false
            if (modifiedIndex < 0 || cursor.isNull(modifiedIndex)) return@use false
            cursor.getLong(modifiedIndex) >= launchedAtMs - 5_000L
        } ?: false
    }.getOrDefault(false)
}

private suspend fun writeMarkdownExport(
    context: Context,
    conversation: Conversation,
    messages: List<UIMessage>,
    options: ImageExportOptions,
): File = withContext(Dispatchers.IO) {
    val content = buildConversationMarkdown(
        title = conversation.title,
        exportedAt = LocalDateTime.now().toLocalString(),
        messages = messages,
        options = options,
        incompleteImagePlaceholder = "[${context.getString(R.string.export_image_incomplete)}]",
        unavailableImagePlaceholder = "[${context.getString(R.string.export_image_unavailable)}]",
    )
    val file = context.appTempFolder.resolve(exportFileName(ChatExportFormat.Markdown))
    var succeeded = false
    try {
        FileOutputStream(file).use { it.write(content.toByteArray(Charsets.UTF_8)) }
        succeeded = true
        file
    } finally {
        if (!succeeded) file.delete()
    }
}

private suspend fun writeImageExport(
    context: Context,
    scope: CoroutineScope,
    density: Density,
    conversation: Conversation,
    messages: List<UIMessage>,
    settings: Settings,
    fontDownloads: FontDownloadService,
    options: ImageExportOptions = ImageExportOptions()
): File {
    preloadChatFontFamily(context, settings.displaySetting, fontDownloads)
    val composer = BitmapComposer(scope)
    val activity = context.getActivity() ?: error("Failed to get activity")

    val bitmap = composer.composableToBitmap(
        activity = activity,
        width = 540.dp,
        screenDensity = density,
        content = {
            CompositionLocalProvider(LocalSettings provides settings) {
                ExportedChatImage(
                    conversation = conversation,
                    messages = messages,
                    options = options
                )
            }
        }
    )

    try {
        return withContext(Dispatchers.IO) {
            val file = context.appTempFolder.resolve(exportFileName(ChatExportFormat.Image))
            var succeeded = false
            try {
                FileOutputStream(file).use { fos ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 90, fos)) { "PNG encoding failed" }
                }
                succeeded = true
                file
            } finally {
                if (!succeeded) file.delete()
            }
        }
    } finally {
        bitmap.recycle()
    }
}

@Composable
private fun ExportedChatImage(
    conversation: Conversation,
    messages: List<UIMessage>,
    options: ImageExportOptions = ImageExportOptions()
) {
    val navBackStack = remember { mutableStateListOf<NavKey>() }
    val navigator = Navigator(navBackStack)
    val toasterState = rememberToasterState()
    RikkihubTheme {
        CompositionLocalProvider(
            LocalNavController provides navigator,
            LocalToaster provides toasterState
        ) {
            Surface(
                modifier = Modifier.width(540.dp) // like 1080p but with density independence
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f, fill = false)) {
                            Text(
                                text = conversation.title,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                            )
                            Text(
                                text = LocalDateTime.now().toLocalString(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        // Use painterResource for the logo
                        val painter = painterResource(id = R.mipmap.ic_launcher_foreground)
                        Image(
                            painter = painter,
                            contentDescription = "Logo",
                            modifier = Modifier.size(60.dp)
                        )
                    }

                    // Messages — 字体只解析一次，所有消息共用（缺失字体文件时安全回退到系统字体）
                    ChatFontProvider(LocalSettings.current.displaySetting) {
                        messages.forEachIndexed { index, message ->
                            ExportedChatMessage(
                                message = message,
                                options = options,
                                prevMessage = messages.getOrNull(index - 1)
                            )
                        }
                    }

                    // Watermark
                    Column {
                        Text(
                            text = stringResource(R.string.export_image_warning),
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                        )
                    }
                }
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun ExportedChatMessage(
    message: UIMessage,
    prevMessage: UIMessage? = null,
    options: ImageExportOptions = ImageExportOptions()
) {
    val parts = remember(message.parts, options.includeReasoning) {
        exportedMessageParts(message.parts, options)
    }
    if (parts.isEmptyUIMessage()) return
    val context = LocalContext.current
    val settings = LocalSettings.current
    val model = message.displayModelOrNull(settings.providers)
    val providerAvatar = remember(message, settings.providers) {
        message.displayProviderAvatarOrNull(settings.providers)
    }
    // Always show model icon for assistant messages in exported images
    val showModelIcon = message.role == MessageRole.ASSISTANT && prevMessage?.role == MessageRole.USER
    val iconLabel = when {
        model?.modelId?.isNotBlank() == true -> model.modelId
        model?.displayName?.isNotBlank() == true -> model.displayName
        else -> "AI"
    }
    val groupedParts = remember(parts) { parts.groupMessageParts() }
    val chatFontFamily = LocalChatFontFamily.current ?: rememberChatFontFamily(settings.displaySetting)
    val fontSizeRatio = settings.displaySetting.fontSizeRatio.coerceIn(0.5f, 2.5f)
    val bodyMedium = MaterialTheme.typography.bodyMedium
    val textStyle = bodyMedium.copy(
        fontSize = bodyMedium.fontSize * fontSizeRatio,
        lineHeight = bodyMedium.lineHeight * fontSizeRatio,
        fontFamily = chatFontFamily,
    )
    val messageContent: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .widthIn(max = (540 * 0.9).dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start
        ) {
            groupedParts.forEach { block ->
                when (block) {
                    is MessagePartBlock.ThinkingBlock -> {
                        if (block.steps.isNotEmpty()) {
                            ChainOfThought(
                                steps = block.steps,
                                collapsedVisibleCount = block.steps.size
                            ) { step ->
                                when (step) {
                                    is ThinkingStep.ReasoningStep -> {
                                        ExportedReasoningStep(
                                            step = step,
                                            expanded = options.expandReasoning,
                                            fontFamily = chatFontFamily,
                                            fontSizeRatio = fontSizeRatio,
                                        )
                                    }

                                    is ThinkingStep.ToolStep -> {
                                        ExportedToolStep(
                                            tool = step.tool
                                        )
                                    }

                                    is ThinkingStep.ServerToolStep -> {
                                        ChatMessageServerToolStep(tool = step.tool)
                                    }
                                }
                            }
                        }
                    }

                    is MessagePartBlock.ChartBlock -> {
                        CompositionLocalProvider(LocalExportContext provides true) {
                            ChartCard(spec = block.spec, renderOnly = true)
                        }
                    }

                    is MessagePartBlock.ContentBlock -> {
                        when (val part = block.part) {
                            is UIMessagePart.Text -> {
                                val text = message.displayTextOf(part)
                                if (text.isNotBlank()) {
                                    ProvideTextStyle(textStyle) {
                                        if (message.role == MessageRole.USER) {
                                            Card(
                                                shape = MaterialTheme.shapes.medium,
                                            ) {
                                                MarkdownBlock(
                                                    content = text,
                                                    modifier = Modifier.padding(8.dp)
                                                )
                                            }
                                        } else {
                                            if (settings.displaySetting.showAssistantBubble) {
                                                Card(
                                                    shape = MaterialTheme.shapes.medium,
                                                    colors = CardDefaults.cardColors(
                                                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                                    )
                                                ) {
                                                    MarkdownBlock(
                                                        content = text,
                                                        modifier = Modifier.padding(8.dp)
                                                    )
                                                }
                                            } else {
                                                MarkdownBlock(
                                                    content = text,
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            is UIMessagePart.Image -> {
                                if (part.isExportableFinalImage()) {
                                    AsyncImage(
                                        model = ImageRequest.Builder(context)
                                            .data(part.url)
                                            .allowHardware(false)
                                            .crossfade(false)
                                            .build(),
                                        contentDescription = stringResource(R.string.setting_provider_page_image),
                                        modifier = Modifier
                                            .sizeIn(maxHeight = 300.dp)
                                            .clip(RoundedCornerShape(12.dp)),
                                    )
                                } else {
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    ) {
                                        Text(
                                            text = "[${stringResource(R.string.export_image_incomplete)}]",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        )
                                    }
                                }
                            }

                            else -> {
                                // Other parts are not rendered in image export for now
                            }
                        }
                    }
                }
            }
        }
    }

    if (showModelIcon) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(top = 8.dp)
        ) {
            AutoAIIcon(
                name = iconLabel,
                avatar = model?.avatar,
                providerAvatar = providerAvatar,
                modifier = Modifier
                    .padding(top = 8.dp)
                    .size(36.dp)
            )

            Text(
                text = iconLabel,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
    }
    messageContent()
}

@Composable
private fun ChainOfThoughtScope.ExportedReasoningStep(
    step: ThinkingStep.ReasoningStep,
    expanded: Boolean,
    fontFamily: FontFamily,
    fontSizeRatio: Float,
) {
    val bodySmall = MaterialTheme.typography.bodySmall
    val reasoningTextStyle = bodySmall.copy(
        fontSize = bodySmall.fontSize * fontSizeRatio,
        lineHeight = bodySmall.lineHeight * fontSizeRatio,
        fontFamily = fontFamily,
    )
    val reasoning = step.reasoning
    val duration = (reasoning.finishedAt?.let { endTime ->
        endTime - reasoning.createdAt
    } ?: (kotlin.time.Clock.System.now() - reasoning.createdAt)).coerceAtLeast(kotlin.time.Duration.ZERO)
    val hasContent = step.hasVisibleContent

    ControlledChainOfThoughtStep(
        expanded = hasContent && expanded,
        onExpandedChange = {},
        icon = {
            androidx.compose.material3.Icon(
                painter = painterResource(R.drawable.deepthink),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.secondary
            )
        },
        label = {
            Text(
                text = stringResource(
                    if (hasContent) R.string.deep_thinking else R.string.deep_thinking_no_summary
                ),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.secondary
            )
        },
        extra = if (duration >= 50.milliseconds) {
            {
                Text(
                    text = duration.toString(DurationUnit.SECONDS, 1),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
        } else {
            null
        },
        contentVisible = hasContent && expanded,
        content = if (hasContent) {
            {
                if (step.isCompactSummaryList) {
                    CompactReasoningSummaryList(
                        segments = step.segments,
                        style = reasoningTextStyle,
                    )
                } else {
                    MarkdownBlock(
                        content = reasoning.reasoning,
                        style = reasoningTextStyle,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        } else {
            null
        },
    )
}

@Composable
private fun ChainOfThoughtScope.ExportedToolStep(
    tool: UIMessagePart.Tool
) {
    val settings = LocalSettings.current
    val isAcp = AcpParts.isAcpTool(tool) || tool.toolName.startsWith(AcpParts.TOOL_PREFIX)
    val diff = remember(tool) { if (isAcp) AcpParts.unifiedDiffOf(tool) else null }
    val toolId = resolveBuiltinToolId(tool.toolName, settings.toolOverrides)
    val arguments = runCatching { tool.inputAsJson() }.getOrNull()
    // 旧版单一记忆工具 memory_tool 的 action
    val memoryAction = runCatching {
        arguments?.jsonObject?.get("action")?.jsonPrimitiveOrNull?.contentOrNull
    }.getOrNull()
    val title = if (isAcp) {
        AcpParts.titleOf(tool)
    } else {
        when (toolId) {
            LEGACY_MEMORY_TOOL -> when (memoryAction) {
                "create" -> stringResource(R.string.chat_message_tool_create_memory)
                "edit" -> stringResource(R.string.chat_message_tool_edit_memory)
                "delete" -> stringResource(R.string.chat_message_tool_delete_memory)
                else -> stringResource(R.string.chat_message_tool_call_generic, tool.toolName)
            }

            BuiltinToolIds.SEARCH_WEB -> {
                val query = runCatching {
                    tool.inputAsJson().jsonObject["query"]?.jsonPrimitiveOrNull?.contentOrNull ?: ""
                }.getOrDefault("")
                stringResource(R.string.chat_message_tool_search_web, query)
            }

            BuiltinToolIds.SCRAPE_WEB -> stringResource(R.string.chat_message_tool_scrape_web)
            else -> memoryToolTitle(toolId, arguments)
                ?: stringResource(R.string.chat_message_tool_call_generic, tool.toolName)
        }
    }
    ControlledChainOfThoughtStep(
        expanded = true,
        onExpandedChange = {},
        icon = {
            Icon(
                imageVector = when (toolId) {
                    LEGACY_MEMORY_TOOL -> when (memoryAction) {
                        "create", "edit" -> HugeIcons.Book04
                        "delete" -> HugeIcons.Book02
                        else -> HugeIcons.Wrench01
                    }

                    MemoryToolNames.READ, MemoryToolNames.LIST, MemoryToolNames.DELETE -> HugeIcons.Book02
                    in MemoryToolNames.WRITES -> HugeIcons.Book04

                    BuiltinToolIds.SEARCH_WEB -> HugeIcons.Search01
                    BuiltinToolIds.SCRAPE_WEB -> HugeIcons.Earth
                    else -> HugeIcons.Wrench01
                },
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.secondary
            )
        },
        label = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.secondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        contentVisible = diff != null,
        content = if (diff != null) {
            {
                DiffView(
                    diff = diff,
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 8,
                    showFileHeader = true,
                )
            }
        } else {
            null
        },
    )
}

private const val LEGACY_MEMORY_TOOL = "memory_tool"

private fun shareIntent(uri: Uri, mimeType: String) = Intent(Intent.ACTION_SEND).apply {
    type = mimeType
    putExtra(Intent.EXTRA_STREAM, uri)
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

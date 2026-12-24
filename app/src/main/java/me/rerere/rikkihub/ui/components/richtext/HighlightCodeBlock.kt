package me.rerere.rikkihub.ui.components.richtext

import android.content.ClipData
import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.highlight.HighlightTextColorPalette
import me.rerere.highlight.buildHighlightText
import me.rerere.highlight.CodeHighlightText
import me.rerere.highlight.CodeHighlighter
import me.rerere.highlight.LocalCodeHighlighter
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.View
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.ui.components.ui.LocalExportContext
import me.rerere.rikkihub.ui.components.webview.WebView
import me.rerere.rikkihub.ui.components.webview.WebViewContentCache
import me.rerere.rikkihub.ui.components.webview.rememberWebViewState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.ui.components.ui.longLineParagraphs
import me.rerere.workspace.WorkspaceFileAlreadyExistsException
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.components.ui.withLongLineParagraphs
import org.koin.compose.koinInject
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.modifier.onClick
import me.rerere.rikkihub.ui.theme.AtomOneDarkPalette
import me.rerere.rikkihub.ui.theme.AtomOneLightPalette
import me.rerere.rikkihub.ui.theme.JetbrainsMono
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.utils.toDp
import kotlin.time.Clock

private const val COLLAPSE_LINES = 10
private const val MAX_HIGHLIGHT_CODE_LENGTH = 4096
private const val STREAM_HIGHLIGHT_THROTTLE_MS = 120L
private val PREVIEWABLE_LANGUAGES = setOf("html", "svg")
private val MARKDOWN_LANGUAGES = setOf("markdown", "md", "plaintext", "text", "txt", "")

internal data class HighlightCacheKey(
    val code: String,
    val language: String,
    val colors: HighlightTextColorPalette,
)

internal object CodeHighlightCache {
    private const val MAX_ENTRIES = 48
    private val lock = Any()
    private val map = object : LinkedHashMap<HighlightCacheKey, AnnotatedString>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<HighlightCacheKey, AnnotatedString>?): Boolean =
            size > MAX_ENTRIES
    }

    fun get(key: HighlightCacheKey): AnnotatedString? = synchronized(lock) { map[key] }

    fun put(key: HighlightCacheKey, value: AnnotatedString) = synchronized(lock) {
        map[key] = value
    }

    fun clear() = synchronized(lock) {
        map.clear()
    }
}

internal fun normalizeCodeBlockLineEndings(code: String): String =
    if ('\r' in code) code.replace("\r\n", "\n").replace('\r', '\n') else code

internal fun splitHighlightedLines(highlighted: AnnotatedString): List<AnnotatedString> {
    val text = highlighted.text
    if (text.isEmpty()) return listOf(AnnotatedString(""))
    val result = ArrayList<AnnotatedString>()
    var start = 0
    while (true) {
        val nl = text.indexOf('\n', start)
        if (nl < 0) {
            result.add(highlighted.subSequence(start, text.length))
            break
        }
        result.add(highlighted.subSequence(start, nl))
        start = nl + 1
    }
    return result
}

/** Workspace bound to the current chat; null outside the chat page or when unbound. */
val LocalChatWorkspaceId = staticCompositionLocalOf<String?> { null }

/** Markdown/plain blocks are saved verbatim; other languages are wrapped in a fence that survives inner backticks. */
internal fun codeBlockMarkdownContent(code: String, language: String): String {
    val lang = language.trim().lowercase()
    if (lang in MARKDOWN_LANGUAGES) return if (code.endsWith("\n")) code else code + "\n"
    val longestRun = Regex("`+").findAll(code).maxOfOrNull { it.value.length } ?: 0
    val fence = "`".repeat(maxOf(3, longestRun + 1))
    return "$fence${language.trim()}\n$code\n$fence\n"
}

private suspend fun saveCodeBlockToWorkspace(
    repository: WorkspaceRepository,
    workspaceId: String,
    content: String,
    timestamp: String,
): WorkspaceFileEntry {
    var attempt = 0
    while (true) {
        try {
            // createFile never overwrites; a collision just bumps the suffix.
            return repository.createFile(workspaceId, codeBlockWorkspaceFileName(timestamp, attempt), content)
        } catch (e: WorkspaceFileAlreadyExistsException) {
            if (++attempt > 20) throw e
        }
    }
}

/** Root-level file name; [attempt] > 0 appends a suffix after a name collision. */
internal fun codeBlockWorkspaceFileName(timestamp: String, attempt: Int): String {
    val base = "code_" + timestamp.replace(Regex("[^0-9A-Za-z]+"), "-").trim('-')
    return if (attempt == 0) "$base.md" else "${base}_$attempt.md"
}

@Composable
private fun rememberHighlightedCode(
    code: String,
    language: String,
    colors: HighlightTextColorPalette,
    completeCodeBlock: Boolean,
): AnnotatedString {
    val highlighter = LocalCodeHighlighter.current
    val normalizedLanguage = remember(language) { language.trim().lowercase() }
    val exporting = LocalExportContext.current
    val cacheKey = remember(code, normalizedLanguage, colors, completeCodeBlock) {
        if (completeCodeBlock && code.length <= MAX_HIGHLIGHT_CODE_LENGTH) {
            HighlightCacheKey(code, normalizedLanguage, colors)
        } else {
            null
        }
    }
    val syncCached = remember(cacheKey, exporting, code) {
        if (code.isEmpty() || code.length > MAX_HIGHLIGHT_CODE_LENGTH) {
            AnnotatedString(code)
        } else {
            cacheKey?.let { CodeHighlightCache.get(it) } ?: if (exporting) {
                buildAnnotatedString {
                    highlighter.highlight(code, normalizedLanguage).forEach { token ->
                        buildHighlightText(token, colors)
                    }
                }.also { built -> cacheKey?.let { CodeHighlightCache.put(it, built) } }
            } else {
                null
            }
        }
    }

    var lastAsync by remember(normalizedLanguage, colors, highlighter) {
        mutableStateOf<AnnotatedString?>(null)
    }
    val latestCode by rememberUpdatedState(code)
    val latestComplete by rememberUpdatedState(completeCodeBlock)

    if (!exporting) {
        LaunchedEffect(normalizedLanguage, colors, highlighter) {
            snapshotFlow { latestCode to latestComplete }
                .distinctUntilChanged()
                .conflate()
                .collect { (src, complete) ->
                    if (src.isEmpty() || src.length > MAX_HIGHLIGHT_CODE_LENGTH) {
                        lastAsync = AnnotatedString(src)
                        return@collect
                    }
                    val key = if (complete) HighlightCacheKey(src, normalizedLanguage, colors) else null
                    val hit = key?.let { CodeHighlightCache.get(it) }
                    if (hit != null) {
                        lastAsync = hit
                        return@collect
                    }
                    val built = withContext(Dispatchers.Default) {
                        buildAnnotatedString {
                            highlighter.highlight(src, normalizedLanguage) { ensureActive() }.forEach { token ->
                                buildHighlightText(token, colors)
                            }
                        }
                    }
                    if (key != null) {
                        CodeHighlightCache.put(key, built)
                    }
                    lastAsync = built
                    if (!complete) {
                        delay(STREAM_HIGHLIGHT_THROTTLE_MS)
                    }
                }
        }
    }

    if (syncCached != null) return syncCached
    val prev = lastAsync
    if (prev != null) {
        if (prev.text == code) return prev
        if (code.length <= MAX_HIGHLIGHT_CODE_LENGTH && code.startsWith(prev.text)) {
            return remember(prev, code) {
                buildAnnotatedString {
                    append(prev)
                    append(code.substring(prev.text.length))
                }
            }
        }
    }
    return remember(code) { AnnotatedString(code) }
}

/**
 * [CodeHighlightText] 的异步版本：首帧先渲染纯文本（或命中已定稿缓存），高亮结果在 Default 线程算好后再替换，
 * 避免流式渲染期间在主线程做语法高亮。
 */
@Composable
private fun AsyncCodeHighlightText(
    code: String,
    language: String,
    modifier: Modifier = Modifier,
    colors: HighlightTextColorPalette = HighlightTextColorPalette.Default,
    fontSize: TextUnit = 12.sp,
    fontFamily: FontFamily = FontFamily.Monospace,
    fontStyle: FontStyle = FontStyle.Normal,
    fontWeight: FontWeight = FontWeight.Normal,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    completeCodeBlock: Boolean = true,
) {
    val annotatedString = rememberHighlightedCode(
        code = code,
        language = language,
        colors = colors,
        completeCodeBlock = completeCodeBlock,
    )

    val block = rememberTextBlock(remember(annotatedString) { annotatedString.withLongLineParagraphs() }, 0)
    Text(
        modifier = modifier.then(block.modifier),
        text = block.text,
        onTextLayout = block.onTextLayout,
        style = LocalTextStyle.current.copy(fontFeatureSettings = "'calt' 0, 'liga' 0, 'clig' 0"),
        fontSize = fontSize,
        fontFamily = fontFamily,
        fontStyle = fontStyle,
        fontWeight = fontWeight,
        lineHeight = lineHeight,
        overflow = overflow,
        softWrap = softWrap,
        maxLines = maxLines,
        minLines = minLines,
    )
}

@Composable
fun HighlightCodeBlock(
    code: String,
    language: String,
    modifier: Modifier = Modifier,
    completeCodeBlock: Boolean = true,
    style: TextStyle? = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    forceShowLineNumbers: Boolean = false,
    forceExpanded: Boolean = false,
) {
    val darkMode = LocalDarkMode.current
    val colorPalette = if (darkMode) AtomOneDarkPalette else AtomOneLightPalette
    val scrollState = rememberScrollState()
    val clipboardManager = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val navController = LocalNavController.current
    val context = LocalContext.current
    val settings = LocalSettings.current
    val normalizedLanguage = remember(language) { language.lowercase() }
    val canInlinePreview = completeCodeBlock && normalizedLanguage in PREVIEWABLE_LANGUAGES
    var previewMode by remember(canInlinePreview, code, normalizedLanguage) {
        mutableStateOf(false)
    }

    var isExpanded by remember(settings.displaySetting.codeBlockAutoCollapse, forceExpanded) {
        mutableStateOf(forceExpanded || !settings.displaySetting.codeBlockAutoCollapse)
    }
    // 超长行不换行时会宽过 Compose 的尺寸上限，也没法分段排版
    val autoWrap = settings.displaySetting.codeBlockAutoWrap ||
        remember(code) { longLineParagraphs(code).isNotEmpty() }
    val showLineNumbers = forceShowLineNumbers || settings.displaySetting.showLineNumbers

    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { uri: Uri? ->
        uri?.let {
            scope.launch(Dispatchers.IO) {
                try {
                    context.contentResolver.openOutputStream(it, "wt")?.use { outputStream ->
                        outputStream.write(code.toByteArray(Charsets.UTF_8))
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }

    Column(
        modifier = modifier
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
            .clip(MaterialTheme.shapes.large)
            .background(MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            HighlightCodeActions(
                language = language,
                scope = scope,
                clipboardManager = clipboardManager,
                code = code,
                createDocumentLauncher = createDocumentLauncher,
                navController = navController,
                completeCodeBlock = completeCodeBlock,
                workspaceId = LocalChatWorkspaceId.current,
                previewMode = previewMode,
                canInlinePreview = canInlinePreview,
                onTogglePreviewMode = {
                    previewMode = !previewMode
                },
            )
        }
        // AMOLED 强劲模式下标题栏和代码区同为纯黑，用分隔线分开
        if (LocalAmoledStrong.current) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        Column(
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp)
        ) {
            when {
                canInlinePreview && previewMode -> {
                    CodeBlockPreview(
                        code = code,
                        language = normalizedLanguage,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp),
                    )
                }
                completeCodeBlock && normalizedLanguage == "mermaid" -> {
                    Mermaid(
                        code = code,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                else -> {
                    val textStyle = LocalTextStyle.current.merge(style)
                    val normalizedCode = remember(code) { normalizeCodeBlockLineEndings(code) }
                    val codeLines = remember(normalizedCode) { normalizedCode.split('\n') }
                    val collapsedCode = remember(codeLines) { codeLines.take(COLLAPSE_LINES).joinToString("\n") }
                    val displayCode = if (isExpanded) normalizedCode else collapsedCode
                    val displayLines = remember(displayCode, isExpanded, codeLines) {
                        if (isExpanded) codeLines else displayCode.split('\n')
                    }

                    // 如果显示行号且自动换行，整块高亮一次后按行切分渲染以保持对齐与跨行语法状态
                    when {
                        showLineNumbers && autoWrap -> {
                            CodeBlockWithLineNumbersWrapped(
                                displayCode = displayCode,
                                displayLines = displayLines,
                                language = language,
                                textStyle = textStyle,
                                colorPalette = colorPalette,
                                completeCodeBlock = completeCodeBlock,
                            )
                        }
                        else -> {
                            CodeBlockDefault(
                                displayCode = displayCode,
                                displayLines = displayLines,
                                language = language,
                                textStyle = textStyle,
                                colorPalette = colorPalette,
                                autoWrap = autoWrap,
                                showLineNumbers = showLineNumbers,
                                scrollState = scrollState,
                                completeCodeBlock = completeCodeBlock,
                            )
                        }
                    }

                    Spacer(Modifier.height(4.dp))
                    // 代码折叠按钮（forceExpanded 时隐藏，避免详情抽屉里出现多余折叠条）
                    if (!forceExpanded && settings.displaySetting.codeBlockAutoCollapse && codeLines.size > COLLAPSE_LINES) {
                        Box(
                            modifier = Modifier
                                .onClick {
                                    isExpanded = !isExpanded
                                }
                                .fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (isExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                    modifier = Modifier.size(textStyle.fontSize.toDp())
                                )
                                Text(
                                    text = if (isExpanded) {
                                        stringResource(id = R.string.code_block_collapse)
                                    } else {
                                        stringResource(id = R.string.code_block_expand)
                                    },
                                    fontSize = textStyle.fontSize,
                                    lineHeight = textStyle.lineHeight,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CodeBlockWithLineNumbersWrapped(
    displayCode: String,
    displayLines: List<String>,
    language: String,
    textStyle: TextStyle,
    colorPalette: HighlightTextColorPalette,
    completeCodeBlock: Boolean,
) {
    val lineNumberWidth = remember(displayLines.size) {
        displayLines.size.toString().length
    }
    val fullHighlighted = rememberHighlightedCode(
        code = displayCode,
        language = language,
        colors = colorPalette,
        completeCodeBlock = completeCodeBlock,
    )
    val highlightedLines = remember(fullHighlighted) {
        splitHighlightedLines(fullHighlighted)
    }
    val codeLineStyle = LocalTextStyle.current.copy(fontFeatureSettings = "'calt' 0, 'liga' 0, 'clig' 0")
    MessageSelectionContainer {
        Column {
            displayLines.forEachIndexed { index, line ->
                Row(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    DisableSelection {
                        Text(
                            text = (index + 1).toString().padStart(lineNumberWidth, ' '),
                            fontSize = textStyle.fontSize,
                            lineHeight = textStyle.lineHeight,
                            fontFamily = JetbrainsMono,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                            softWrap = false,
                            modifier = Modifier.padding(end = 8.dp)
                        )
                    }
                    val block = rememberTextBlock(
                        remember(highlightedLines, index, line) {
                            highlightedLines.getOrElse(index) { AnnotatedString(line) }.withLongLineParagraphs()
                        },
                        index + 1,
                    )
                    Text(
                        text = block.text,
                        onTextLayout = block.onTextLayout,
                        style = codeLineStyle,
                        fontSize = textStyle.fontSize,
                        lineHeight = textStyle.lineHeight,
                        fontFamily = JetbrainsMono,
                        overflow = TextOverflow.Visible,
                        softWrap = true,
                        modifier = Modifier.weight(1f).then(block.modifier),
                    )
                }
            }
        }
    }
}

@Composable
private fun CodeBlockDefault(
    displayCode: String,
    displayLines: List<String>,
    language: String,
    textStyle: TextStyle,
    colorPalette: HighlightTextColorPalette,
    autoWrap: Boolean,
    showLineNumbers: Boolean,
    scrollState: ScrollState,
    completeCodeBlock: Boolean,
) {
    Row(
        modifier = Modifier.then(
            if (autoWrap) {
                Modifier
            } else {
                Modifier.horizontalScroll(scrollState)
            }
        )
    ) {
        // 行号列
        if (showLineNumbers) {
            val lineNumberWidth = remember(displayLines.size) {
                displayLines.size.toString().length
            }
            // The enclosing chat may also own a selection registrar.
            DisableSelection {
                Column(
                    modifier = Modifier.padding(end = 8.dp)
                ) {
                    displayLines.forEachIndexed { index, _ ->
                        Text(
                            text = (index + 1).toString().padStart(lineNumberWidth, ' '),
                            fontSize = textStyle.fontSize,
                            lineHeight = textStyle.lineHeight,
                            fontFamily = JetbrainsMono,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                            softWrap = false,
                        )
                    }
                }
            }
        }

        // 代码列
        MessageSelectionContainer {
            AsyncCodeHighlightText(
                code = displayCode,
                language = language,
                modifier = if (completeCodeBlock) Modifier.animateContentSize() else Modifier,
                fontSize = textStyle.fontSize,
                lineHeight = textStyle.lineHeight,
                colors = colorPalette,
                overflow = TextOverflow.Visible,
                softWrap = autoWrap,
                fontFamily = JetbrainsMono,
                completeCodeBlock = completeCodeBlock,
            )
        }
    }
}

@Composable
private fun HighlightCodeActions(
    language: String,
    scope: CoroutineScope,
    clipboardManager: Clipboard,
    code: String,
    createDocumentLauncher: ManagedActivityResultLauncher<String, Uri?>,
    navController: Navigator,
    completeCodeBlock: Boolean = true,
    workspaceId: String? = null,
    previewMode: Boolean = false,
    canInlinePreview: Boolean = false,
    onTogglePreviewMode: () -> Unit = {},
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = language,
            fontSize = 12.sp,
            lineHeight = 12.sp,
            fontFamily = JetbrainsMono,
            color = MaterialTheme.colorScheme.onSurfaceVariant
                .copy(alpha = 0.5f),
        )
        Spacer(Modifier.weight(1f))
        Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val iconSize = 16.dp
            val iconTint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)

            Icon(
                imageVector = HugeIcons.Download04,
                contentDescription = stringResource(id = R.string.chat_page_save),
                tint = iconTint,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .onClick {
                        val extension = when (language.lowercase()) {
                            "kotlin" -> "kt"
                            "java" -> "java"
                            "python" -> "py"
                            "javascript" -> "js"
                            "typescript" -> "ts"
                            "cpp", "c++" -> "cpp"
                            "c" -> "c"
                            "html" -> "html"
                            "css" -> "css"
                            "xml" -> "xml"
                            "json" -> "json"
                            "yaml", "yml" -> "yml"
                            "markdown", "md" -> "md"
                            "sql" -> "sql"
                            "sh", "bash" -> "sh"
                            "svg" -> "svg"
                            else -> "txt"
                        }
                        createDocumentLauncher.launch(
                            "code_${
                                Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
                            }.$extension"
                        )
                    }
                    .padding(4.dp)
                    .size(iconSize)
            )

            if (workspaceId != null && completeCodeBlock) {
                Icon(
                    imageVector = HugeIcons.FileImport,
                    contentDescription = stringResource(id = R.string.code_block_save_to_workspace),
                    tint = iconTint,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .onClick {
                            scope.launch {
                                val content = codeBlockMarkdownContent(code, language)
                                val timestamp = Clock.System.now()
                                    .toLocalDateTime(TimeZone.currentSystemDefault()).toString()
                                try {
                                    val entry = saveCodeBlockToWorkspace(workspaceRepository, workspaceId, content, timestamp)
                                    toaster.show(
                                        context.getString(R.string.code_block_saved_to_workspace, entry.name),
                                        type = ToastType.Success,
                                    )
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    toaster.show(
                                        context.getString(
                                            R.string.code_block_save_to_workspace_failed,
                                            e.message ?: e.javaClass.simpleName,
                                        ),
                                        type = ToastType.Error,
                                    )
                                }
                            }
                        }
                        .padding(4.dp)
                        .size(iconSize)
                )
            }

            Icon(
                imageVector = HugeIcons.Copy01,
                contentDescription = stringResource(id = R.string.code_block_copy),
                tint = iconTint,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .onClick {
                        scope.launch {
                            clipboardManager.setClipEntry(ClipEntry(ClipData.newPlainText("code", code)))
                        }
                    }
                    .padding(4.dp)
                    .size(iconSize)
            )

            val normalizedLanguage = language.lowercase()
            if (canInlinePreview) {
                Icon(
                    imageVector = if (previewMode) HugeIcons.Code else HugeIcons.View,
                    contentDescription = if (previewMode) "Code" else stringResource(id = R.string.code_block_preview),
                    tint = iconTint,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .onClick {
                            onTogglePreviewMode()
                        }
                        .padding(4.dp)
                        .size(iconSize)
                )
            }

            if (completeCodeBlock && normalizedLanguage in PREVIEWABLE_LANGUAGES) {
                Icon(
                    imageVector = HugeIcons.Eye,
                    contentDescription = stringResource(id = R.string.code_block_preview),
                    tint = iconTint,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .onClick {
                            val content = buildCodePreviewHtml(code = code, language = normalizedLanguage)
                            val contentId = WebViewContentCache.store(context.cacheDir, content)
                            navController.navigate(Screen.WebView(contentId = contentId))
                        }
                        .padding(4.dp)
                        .size(iconSize)
                )
            }
        }
    }
}

@Composable
private fun CodeBlockPreview(
    code: String,
    language: String,
    modifier: Modifier = Modifier,
) {
    val state = rememberWebViewState(
        data = buildCodePreviewHtml(code = code, language = language),
        baseUrl = "https://rikkihub.local",
        mimeType = "text/html",
        settings = {
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
        }
    )

    WebView(
        state = state,
        modifier = modifier.clip(RoundedCornerShape(4.dp)),
    )
}

private fun buildCodePreviewHtml(code: String, language: String): String {
    return if (language == "svg") {
        """<!DOCTYPE html><html><body style="margin:0;display:flex;justify-content:center;align-items:center;min-height:100vh;">$code</body></html>"""
    } else {
        code
    }
}

class HighlightCodeVisualTransformation(
    val language: String,
    val highlighter: CodeHighlighter,
    val darkMode: Boolean
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val annotatedString = try {
            val colorPalette = if (darkMode) AtomOneDarkPalette else AtomOneLightPalette
            if (text.text.isEmpty()) {
                AnnotatedString("")
            } else {
                val tokens = highlighter.highlight(text.text, language)
                buildAnnotatedString {
                    tokens.forEach { token ->
                        buildHighlightText(token, colorPalette)
                    }
                }
            }
        } catch (e: Exception) {
            AnnotatedString(text.text)
        }

        return TransformedText(
            text = annotatedString,
            offsetMapping = OffsetMapping.Identity
        )
    }
}

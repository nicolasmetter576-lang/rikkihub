package me.rerere.rikkihub.ui.components.richtext

import android.content.ClipData
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.withAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.components.table.DataTable
import me.rerere.rikkihub.ui.components.ui.LONG_LINE_CHARS
import me.rerere.rikkihub.ui.components.ui.LocalExportContext
import me.rerere.rikkihub.ui.components.ui.rememberLongLineText
import me.rerere.rikkihub.ui.components.ui.withLongLineParagraphs
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.modifier.onClick
import me.rerere.rikkihub.ui.theme.JetbrainsMono
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.utils.toDp
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.LeafASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.MarkdownParser
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import kotlin.time.Clock
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import me.rerere.rikkihub.ui.theme.ReadingTheme
import me.rerere.rikkihub.ui.theme.ReadingColors

private val flavour by lazy {
    GFMFlavourDescriptor(
        makeHttpsAutoLinks = true, useSafeLinks = true
    )
}

private const val SYNC_SETTLED_PARSE_LIMIT = 2_000
private const val STREAM_MARKDOWN_THROTTLE_MS = 36L

val THINKING_REGEX = Regex("<think>([\\s\\S]*?)(?:</think>|$)", RegexOption.DOT_MATCHES_ALL)
private val BREAK_LINE_REGEX = Regex("(?i)<br\\s*/?>")

private val LINE_ENDING_REGEX = Regex("\r\n?")

/** 解析器只认 \n 换行：CRLF 里残留的 \r 会让围栏行匹配不上（结尾的 ``` 不被当作闭合）。 */
internal fun normalizeMarkdownLineEndings(content: String): String =
    if ('\r' in content) content.replace(LINE_ENDING_REGEX, "\n") else content

// 预处理markdown内容
private fun preProcess(rawContent: String): String =
    normalizeLatexDelimiters(normalizeMarkdownLineEndings(rawContent), collapseBlockLineBreaks = true)

@Preview(showBackground = true)
@Composable
private fun MarkdownPreview() {
    MaterialTheme {
        CompositionLocalProvider(LocalSettings provides Settings()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                MarkdownBlock(
                    content = "Hi there!", modifier = Modifier.background(Color.Red)
                )
                MarkdownBlock(
                    content = """
                    ### 🌍 This is Markdown Test This Markdown Test
                    1. How many roads must a man walk down
                        * the slings and arrows of outrageous fortune, Or to take arms against a sea of troubles,
                        * by opposing end them.
                            * How many times must a man look up, Before he can see the sky?
                            * How many times $ f(x) = \sum_{n=0}^{\infty} \frac{f^{(n)}(a)}{n!}(x-a)^n$
                    2. How many times must a man look up, Before he can see the sky?

                    * [ ] Before they're allowed to be free? Yes, 'n' how many times can a man turn his head
                    * [x] Before they're allowed to be free? Yes, 'n' how many times can a man turn his head

                    4. For in that sleep of death what dreams may come [citation](1)

                    This is Markdown Test, This <br/> is Markdown Test.
                    ha<br/>ha

                    ***
                    This is Markdown Test, This is Markdown Test.

                    | Name | Age | Address | Email | Job | Homepage |
                    | ---- | --- | ------- | ----- | --- | -------- |
                    | John | 25  | New York | john@example.com | Software Engineer | john.com |
                    | Jane | 26  | London   | jane@example.com | Data Scientist | jane.com |

                    ## HTML Escaping
                    This is a &gt;  test
                """.trimIndent()
                )
            }
        }
    }
}

internal data class MarkdownParseResult(
    val preprocessed: String,
    val astTree: ASTNode,
    val hasHtml: Boolean,
    val htmlDocument: Document? = null,
)

internal object SettledMarkdownAstCache {
    private const val MAX_CHARS = 512_000
    private const val MAX_ENTRY_CHARS = 32_000
    private val lock = Any()
    private var currentChars = 0
    private val map = LinkedHashMap<String, MarkdownParseResult>(64, 0.75f, true)

    fun get(key: String): MarkdownParseResult? = synchronized(lock) {
        map[key]
    }

    fun put(key: String, value: MarkdownParseResult) {
        if (key.length > MAX_ENTRY_CHARS) return
        val weight = key.length.coerceAtLeast(1)
        synchronized(lock) {
            if (map.put(key, value) == null) {
                currentChars += weight
            }
            val iterator = map.entries.iterator()
            while (currentChars > MAX_CHARS && iterator.hasNext()) {
                val eldest = iterator.next()
                currentChars -= eldest.key.length.coerceAtLeast(1)
                iterator.remove()
            }
        }
    }

    fun clear() = synchronized(lock) {
        map.clear()
        currentChars = 0
    }
}

private fun ASTNode.containsHtml(): Boolean {
    if (type == MarkdownElementTypes.HTML_BLOCK || type == MarkdownTokenTypes.HTML_TAG) return true
    return children.any { it.containsHtml() }
}

internal fun parseMarkdown(content: String): MarkdownParseResult {
    val preprocessed = preProcess(content)
    val astTree = MarkdownParser(flavour).buildMarkdownTreeFromString(preprocessed)
    val hasHtml = astTree.containsHtml()
    val htmlDocument = if (hasHtml) {
        val html = generateMarkdownHtml(
            content = content,
            parsed = MarkdownParseResult(preprocessed = preprocessed, astTree = astTree, hasHtml = true),
        )
        Jsoup.parse(html)
    } else {
        null
    }
    return MarkdownParseResult(
        preprocessed = preprocessed,
        astTree = astTree,
        hasHtml = hasHtml,
        htmlDocument = htmlDocument,
    )
}

internal data class ParsedMarkdownSnapshot(
    val source: String,
    val result: MarkdownParseResult,
)

/**
 * 选取当前可安全渲染的 Markdown 快照：
 * - 同步/缓存命中当前 [content] 优先；
 * - 异步结果精确匹配 [content] 直接复用；
 * - 仅在流式追加阶段允许复用前缀帧（避免节流间隔闪烁回纯文本）；
 * - 切分支、编辑、缩短或解析失败时返回 null，退回纯文本，不残留旧分支内容。
 */
internal fun resolveMarkdownSnapshot(
    content: String,
    isStreaming: Boolean,
    syncParsed: MarkdownParseResult?,
    asyncSnapshot: ParsedMarkdownSnapshot?,
): ParsedMarkdownSnapshot? {
    if (syncParsed != null) return ParsedMarkdownSnapshot(content, syncParsed)
    val cached = asyncSnapshot ?: return null
    if (cached.source == content) return cached
    if (isStreaming && cached.source.isNotEmpty() && content.startsWith(cached.source)) return cached
    return null
}

internal val LocalParagraphSpacingRatio = compositionLocalOf { 1f }

internal val LocalMessageShell = compositionLocalOf<ColorScheme?> { null }

@Composable
internal fun MessageTextTheme(paper: ReadingColors?, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalMessageShell provides if (paper == null) null else MaterialTheme.colorScheme) {
        ReadingTheme(paper, content)
    }
}

@Composable
internal fun OriginalBlockTheme(content: @Composable () -> Unit) {
    val shell = LocalMessageShell.current
    val ink = shell?.onSurface ?: LocalContentColor.current
    val text = LocalTextStyle.current
    MaterialTheme(colorScheme = shell ?: MaterialTheme.colorScheme) {
        CompositionLocalProvider(
            LocalContentColor provides ink,
            LocalTextStyle provides if (shell == null) text else text.copy(color = ink),
            LocalReadingColors provides null,
            LocalMessageShell provides null,
            content = content,
        )
    }
}

// Only the composed list item owns the layout objects. Drafts store offsets into displayed text.
internal class MessageTextLayout(val message: kotlin.uuid.Uuid) {
    var item: LayoutCoordinates? = null
    val paragraphs = mutableSetOf<Paragraph>()
    var revision by mutableStateOf(Any())
    val parsing = mutableSetOf<Int>()

    inner class Paragraph(val part: Int, val start: Int, val sourceHash: Int) {
        var coordinates: LayoutCoordinates? = null
        var result: TextLayoutResult? = null

        fun measured(layout: TextLayoutResult) {
            result = layout
            revision = Any()
        }
    }
}

internal val LocalMessageTextLayout = compositionLocalOf<MessageTextLayout?> { null }

private class ReadingBody(val layout: MessageTextLayout, val part: Int, val source: String)
private val LocalReadingBody = compositionLocalOf<ReadingBody?> { null }

@Composable
private fun rememberParagraphLayout(body: ReadingBody?, start: Int): MessageTextLayout.Paragraph? {
    if (body == null) return null
    val paragraph = remember(body, start) {
        body.layout.Paragraph(body.part, start, body.source.hashCode())
    }
    DisposableEffect(paragraph) {
        body.layout.paragraphs.add(paragraph)
        onDispose { body.layout.paragraphs.remove(paragraph) }
    }
    return paragraph
}

@Composable
internal fun ChatMessageBody(
    content: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    onClickCitation: (String) -> Unit = {},
    isStreaming: Boolean = false,
    readingPart: Int? = null,
) {
    val display = LocalSettings.current.displaySetting
    val layout = LocalMessageTextLayout.current
    val body = remember(layout, readingPart, content, isStreaming) {
        if (layout != null && readingPart != null && !isStreaming) ReadingBody(layout, readingPart, content) else null
    }
    val bodyStyle = style.copy(
        color = if (LocalMessageShell.current == null) style.color else MaterialTheme.colorScheme.onSurface,
        fontWeight = FontWeight(display.chatFontWeight),
        lineHeight = style.lineHeight * display.chatLineHeightRatio,
        letterSpacing = if (display.chatLetterSpacingSp == 0f) {
            style.letterSpacing
        } else {
            val base = if (style.letterSpacing.isSp) style.letterSpacing.value else 0f
            (base + display.chatLetterSpacingSp).sp
        },
    )
    if (display.renderChatMarkdown) {
        CompositionLocalProvider(
            LocalParagraphSpacingRatio provides display.chatParagraphSpacingRatio,
            LocalReadingBody provides body,
        ) {
            MarkdownBlock(
                content = content,
                modifier = modifier,
                style = bodyStyle,
                onClickCitation = onClickCitation,
                isStreaming = isStreaming,
            )
        }
    } else {
        PlainBody(content, modifier, bodyStyle, body)
    }
}

@Composable
private fun PlainBody(content: String, modifier: Modifier, style: TextStyle, body: ReadingBody?) {
    val paragraph = rememberParagraphLayout(body, -1)
    val quoteStyle = rememberQuotedTextStyle()
    val findStyle = rememberFindHighlightStyle()
    val text = remember(content, quoteStyle, findStyle) {
        AnnotatedString(content).withQuotedTextHighlight(quoteStyle).withFindHighlight(findStyle)
            .withLongLineParagraphs()
    }
    val block = rememberTextBlock(text, -1)
    Text(
        text = block.text,
        style = style,
        modifier = modifier.padding(horizontal = 4.dp).trackPosition(paragraph).then(block.modifier),
        onTextLayout = {
            paragraph?.measured(it)
            block.onTextLayout(it)
        },
    )
}

/** 有超长行的正文按纯文本分段显示。围栏代码由代码块自己分段，内嵌图片的数据不当文字排版，都不算在内。 */
internal fun hasLongProseLine(content: String): Boolean {
    if (content.length <= LONG_LINE_CHARS) return false
    var fence: String? = null
    var start = 0
    while (start < content.length) {
        val end = content.indexOf('\n', start).let { if (it < 0) content.length else it }
        if (end - start > LONG_LINE_CHARS) {
            if (fence == null && end - start - inlineImageChars(content, start, end) > LONG_LINE_CHARS) return true
        } else {
            // 引用和列表里的围栏前面还有标记
            val line = content.substring(start, end).trim().trimStart('>', '-', '*', '+', ' ', '\t')
            val open = fence
            if (open != null) {
                if (line.length >= open.length && line.startsWith(open) && line.all { it == open[0] }) fence = null
            } else if (line.startsWith("```") || line.startsWith("~~~")) {
                val marker = line.takeWhile { it == line[0] }
                if (marker[0] == '~' || '`' !in line.substring(marker.length)) fence = marker
            }
        }
        start = end + 1
    }
    return false
}

private fun inlineImageChars(content: String, start: Int, end: Int): Int {
    var total = 0
    var at = content.indexOf("data:image/", start)
    while (at in start until end) {
        var stop = at
        while (stop < end && !content[stop].isWhitespace() && content[stop] !in ")\"'>") stop++
        val embedded = content.startsWith("](", at - 2) || content.startsWith("src=", at - 5)
        if (stop < end && embedded) total += stop - at
        at = content.indexOf("data:image/", stop)
    }
    return total
}

@Composable
fun MarkdownBlock(
    content: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    onClickCitation: (String) -> Unit = {},
    isStreaming: Boolean = false,
) {
    val body = LocalReadingBody.current?.takeIf { it.source == content }
    if (remember(content) { hasLongProseLine(content) }) {
        PlainBody(content, modifier, style, body)
        return
    }
    val exporting = LocalExportContext.current
    val syncParsed = remember(content, isStreaming, exporting) {
        SettledMarkdownAstCache.get(content) ?: if (exporting || (!isStreaming && content.length <= SYNC_SETTLED_PARSE_LIMIT)) {
            runCatching { parseMarkdown(content) }.getOrNull()?.also { parsed ->
                if (!isStreaming) {
                    SettledMarkdownAstCache.put(content, parsed)
                }
            }
        } else {
            null
        }
    }

    var asyncData by remember { mutableStateOf<ParsedMarkdownSnapshot?>(null) }
    val updatedContent by rememberUpdatedState(content)
    val updatedStreaming by rememberUpdatedState(isStreaming)

    if (!exporting) {
        LaunchedEffect(Unit) {
            snapshotFlow { updatedContent to updatedStreaming }
                .distinctUntilChanged()
                .conflate()
                .collect { (text, streaming) ->
                    val cached = SettledMarkdownAstCache.get(text)
                    if (cached != null) {
                        asyncData = ParsedMarkdownSnapshot(text, cached)
                        return@collect
                    }
                    if (!streaming && text.length <= SYNC_SETTLED_PARSE_LIMIT) {
                        val parsed = runCatching { parseMarkdown(text) }.getOrNull()
                        if (parsed != null) {
                            SettledMarkdownAstCache.put(text, parsed)
                            asyncData = ParsedMarkdownSnapshot(text, parsed)
                        } else if (updatedContent == text) {
                            asyncData = null
                        }
                        return@collect
                    }
                    val parsed = withContext(Dispatchers.Default) {
                        runCatching { parseMarkdown(text) }
                            .onFailure { it.printStackTrace() }
                            .getOrNull()
                    }
                    if (parsed != null) {
                        if (!streaming) {
                            SettledMarkdownAstCache.put(text, parsed)
                        }
                        asyncData = ParsedMarkdownSnapshot(text, parsed)
                    } else if (updatedContent == text) {
                        asyncData = null
                    }
                    if (streaming) {
                        delay(STREAM_MARKDOWN_THROTTLE_MS)
                    }
                }
        }
    }

    val snapshot = resolveMarkdownSnapshot(content, isStreaming, syncParsed, asyncData)
    val parsed = snapshot?.result
    when {
        parsed == null -> {
            if (body != null) DisposableEffect(body) {
                body.layout.parsing.add(body.part)
                onDispose {
                    body.layout.parsing.remove(body.part)
                    body.layout.revision = Any()
                }
            }
            ProvideTextStyle(style) {
                Text(
                    text = rememberLongLineText(content),
                    modifier = modifier.padding(horizontal = 4.dp),
                )
            }
        }

        parsed.hasHtml -> {
            MarkdownNew(
                content = snapshot.source,
                modifier = modifier,
                style = style,
                onClickCitation = onClickCitation,
                parsed = parsed,
            )
        }

        else -> {
            ProvideTextStyle(style) {
                Column(
                    modifier = modifier.padding(horizontal = 4.dp)
                ) {
                    val children = parsed.astTree.children
                    children.fastForEach { child ->
                        if (child.type == MarkdownTokenTypes.EOL && child.children.isEmpty()) return@fastForEach
                        // A fresh AST can still contain unchanged literal paragraphs. Give Compose their stable text.
                        val leaf = if (child.type == MarkdownElementTypes.PARAGRAPH) child.children.singleOrNull() else null
                        if (leaf is LeafASTNode && leaf.type == MarkdownTokenTypes.TEXT) {
                            PlainParagraph(leaf.getTextInNode(parsed.preprocessed), child !== children.last(), body, child.startOffset)
                        } else if (child.type == MarkdownElementTypes.PARAGRAPH) {
                            Paragraph(child, parsed.preprocessed, onClickCitation = onClickCitation, modifier = Modifier, body = body)
                        } else {
                            MarkdownNode(
                                node = child, content = parsed.preprocessed, onClickCitation = onClickCitation
                            )
                        }
                    }
                }
            }
        }
    }
}

// for debug
private fun dumpAst(node: ASTNode, text: String, indent: String = "") {
    println("$indent${node.type} ${if (node.children.isEmpty()) node.getTextInNode(text) else ""} | ${node.javaClass.simpleName}")
    node.children.fastForEach {
        dumpAst(it, text, "$indent  ")
    }
}

object HeaderStyle {
    private const val LINE_HEIGHT_RATIO = 1.25f

    fun fromLevel(level: Int, fontSizeRatio: Float): TextStyle {
        val fontSize = when (level) {
            1 -> 24.sp
            2 -> 22.sp
            3 -> 20.sp
            4 -> 18.sp
            5 -> 16.sp
            else -> 14.sp
        } * fontSizeRatio

        return TextStyle(
            fontStyle = FontStyle.Normal,
            fontWeight = FontWeight.Bold,
            fontSize = fontSize,
            lineHeight = fontSize * LINE_HEIGHT_RATIO,
        )
    }

    fun verticalPadding(level: Int) = when (level) {
        1 -> 16.dp
        2 -> 14.dp
        3 -> 12.dp
        4 -> 10.dp
        5 -> 8.dp
        else -> 6.dp
    }

    fun fromMarkdownType(type: IElementType, fontSizeRatio: Float): TextStyle = fromLevel(
        level = when (type) {
            MarkdownElementTypes.ATX_1 -> 1
            MarkdownElementTypes.ATX_2 -> 2
            MarkdownElementTypes.ATX_3 -> 3
            MarkdownElementTypes.ATX_4 -> 4
            MarkdownElementTypes.ATX_5 -> 5
            MarkdownElementTypes.ATX_6 -> 6
            else -> 6
        },
        fontSizeRatio = fontSizeRatio,
    )

    fun verticalPadding(type: IElementType) = verticalPadding(
        level = when (type) {
            MarkdownElementTypes.ATX_1 -> 1
            MarkdownElementTypes.ATX_2 -> 2
            MarkdownElementTypes.ATX_3 -> 3
            MarkdownElementTypes.ATX_4 -> 4
            MarkdownElementTypes.ATX_5 -> 5
            else -> 6
        }
    )
}

@Composable
private fun MarkdownNode(
    node: ASTNode,
    content: String,
    modifier: Modifier = Modifier,
    onClickCitation: (String) -> Unit = {},
    listLevel: Int = 0
) {
    when (node.type) {
        // 文件根节点
        MarkdownElementTypes.MARKDOWN_FILE -> {
            node.children.fastForEach { child ->
                MarkdownNode(
                    node = child, content = content, modifier = modifier, onClickCitation = onClickCitation
                )
            }
        }

        // 段落
        MarkdownElementTypes.PARAGRAPH -> {
            Paragraph(
                node = node, content = content, modifier = modifier, onClickCitation = onClickCitation
            )
        }

        // 标题
        MarkdownElementTypes.ATX_1, MarkdownElementTypes.ATX_2, MarkdownElementTypes.ATX_3, MarkdownElementTypes.ATX_4, MarkdownElementTypes.ATX_5, MarkdownElementTypes.ATX_6 -> {
            val style = HeaderStyle.fromMarkdownType(
                type = node.type,
                fontSizeRatio = LocalSettings.current.displaySetting.fontSizeRatio,
            )
            val headingPadding = HeaderStyle.verticalPadding(node.type)
            ProvideTextStyle(value = LocalTextStyle.current.merge(style)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    node.children.fastForEach { node ->
                        if (node.type == MarkdownTokenTypes.ATX_CONTENT) {
                            Paragraph(
                                node = node,
                                content = content,
                                onClickCitation = onClickCitation,
                                modifier = modifier.padding(vertical = headingPadding),
                                trim = true,
                            )
                        }
                    }
                }
            }
        }

        // 列表
        MarkdownElementTypes.UNORDERED_LIST -> {
            UnorderedListNode(
                node = node,
                content = content,
                modifier = modifier,
                onClickCitation = onClickCitation,
                level = listLevel
            )
        }

        MarkdownElementTypes.ORDERED_LIST -> {
            OrderedListNode(
                node = node,
                content = content,
                modifier = modifier,
                onClickCitation = onClickCitation,
                level = listLevel
            )
        }

        // Checkbox
        GFMTokenTypes.CHECK_BOX -> {
            val isChecked = node.getTextInNode(content).trim() == "[x]"
            Surface(
                shape = RoundedCornerShape(2.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f),
                modifier = modifier,
            ) {
                Box(
                    modifier = Modifier
                        .padding(2.dp)
                        .size(LocalTextStyle.current.fontSize.toDp() * 0.8f),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isChecked) {
                        Icon(
                            imageVector = HugeIcons.Tick01,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        // 引用块
        MarkdownElementTypes.BLOCK_QUOTE -> {
            ProvideTextStyle(LocalTextStyle.current.copy(fontStyle = FontStyle.Italic)) {
                val borderColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f)
                val bgColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f)
                Column(
                    modifier = Modifier
                        .drawWithContent {
                            drawContent()
                            drawRect(
                                color = bgColor, size = size
                            )
                            drawRect(
                                color = borderColor, size = Size(10f, size.height)
                            )
                        }
                        .padding(8.dp)) {
                    node.children.fastForEach { child ->
                        MarkdownNode(
                            node = child, content = content, onClickCitation = onClickCitation
                        )
                    }
                }
            }
        }

        // 链接
        MarkdownElementTypes.INLINE_LINK -> {
            val linkDest = node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_DESTINATION)
                ?.getTextInNode(content)
                ?.trim()
                ?.removeSurrounding("<", ">")
                ?.trim()
                .orEmpty()
            val linkText = node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_TEXT)
                ?.getTextInNode(content)
                ?.trim { it == '[' || it == ']' }
                ?.takeIf { it.isNotEmpty() }
                ?: linkDest
            val uriHandler = LocalUriHandler.current
            Text(
                text = linkText,
                color = MaterialTheme.colorScheme.primary,
                textDecoration = TextDecoration.Underline,
                modifier = modifier.clickable {
                    if (linkDest.isNotEmpty()) {
                        uriHandler.openUri(linkDest)
                    }
                })
        }

        // 加粗和斜体
        MarkdownElementTypes.EMPH -> {
            ProvideTextStyle(TextStyle(fontStyle = FontStyle.Italic)) {
                node.children.fastForEach { child ->
                    MarkdownNode(
                        node = child, content = content, modifier = modifier, onClickCitation = onClickCitation
                    )
                }
            }
        }

        MarkdownElementTypes.STRONG -> {
            ProvideTextStyle(TextStyle(fontWeight = FontWeight.Bold)) {
                node.children.fastForEach { child ->
                    MarkdownNode(
                        node = child, content = content, modifier = modifier, onClickCitation = onClickCitation
                    )
                }
            }
        }

        // GFM 特殊元素
        GFMElementTypes.STRIKETHROUGH -> {
            Text(
                text = node.getTextInNode(content), textDecoration = TextDecoration.LineThrough, modifier = modifier
            )
        }

        GFMElementTypes.TABLE -> {
            TableNode(node = node, content = content, modifier = modifier)
        }

        MarkdownTokenTypes.HORIZONTAL_RULE -> {
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 16.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                thickness = 0.5.dp
            )
        }

        // 图片
        MarkdownElementTypes.IMAGE -> {
            val altText = node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_TEXT)?.getTextInNode(content) ?: ""
            val imageUrl =
                node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_DESTINATION)?.getTextInNode(content) ?: ""
            Column(
                modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally
            ) {
                WorkspaceMarkdownImage(
                    url = imageUrl,
                    contentDescription = altText,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .widthIn(min = 120.dp)
                        .heightIn(min = 120.dp),
                )
            }
        }

        GFMElementTypes.INLINE_MATH -> {
            val formula = node.getTextInNode(content)
            val enableLatexRendering = LocalSettings.current.displaySetting.enableLatexRendering
            if (enableLatexRendering) {
                MathInline(
                    formula, modifier = modifier.padding(horizontal = 1.dp),
                    fontSize = LocalTextStyle.current.fontSize
                )
            } else {
                Text(
                    text = formula,
                    fontFamily = FontFamily.Monospace,
                    modifier = modifier.padding(horizontal = 1.dp)
                )
            }
        }

        GFMElementTypes.BLOCK_MATH -> {
            val formula = node.getTextInNode(content)
            val enableLatexRendering = LocalSettings.current.displaySetting.enableLatexRendering
            if (enableLatexRendering) {
                MathBlock(
                    formula, modifier = modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    fontSize = LocalTextStyle.current.fontSize
                )
            } else {
                Text(
                    text = formula,
                    fontFamily = FontFamily.Monospace,
                    modifier = modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp)
                )
            }
        }

        MarkdownElementTypes.CODE_SPAN -> {
            val code = node.getTextInNode(content).trim('`')
            Text(
                text = code,
                fontFamily = JetbrainsMono,
                style = LocalTextStyle.current.copy(fontFeatureSettings = "'calt' 0, 'liga' 0, 'clig' 0"),
                modifier = modifier
            )
        }

        MarkdownElementTypes.CODE_BLOCK -> {
            val code = node.getTextInNode(content)
            Text(
                text = code,
                modifier = modifier,
            )
        }

        // 代码块
        MarkdownElementTypes.CODE_FENCE -> {
            // 这里不能直接取CODE_FENCE_CONTENT的内容，因为首行indent没有包含在内
            // 因此，需要往上找到最后一个EOL元素，用它来作为代码块的起始offset
            val contentStartIndex = node.children.indexOfFirst { it.type == MarkdownTokenTypes.CODE_FENCE_CONTENT }
            if (contentStartIndex == -1) return
            val eolElement =
                node.children.subList(0, contentStartIndex).findLast { it.type == MarkdownTokenTypes.EOL } ?: return
            val codeContentStartOffset = eolElement.endOffset
            val codeContentEndOffset =
                node.children.findLast { it.type == MarkdownTokenTypes.CODE_FENCE_CONTENT }?.endOffset ?: return
            val code = content.substring(
                codeContentStartOffset, codeContentEndOffset
            ).trimIndent()

            val language =
                node.findChildOfTypeRecursive(MarkdownTokenTypes.FENCE_LANG)?.getTextInNode(content) ?: "plaintext"
            val hasEnd = node.findChildOfTypeRecursive(MarkdownTokenTypes.CODE_FENCE_END) != null

            TextPath(node.startOffset) {
                OriginalBlockTheme {
                    HighlightCodeBlock(
                        code = code,
                        language = language,
                        modifier = Modifier
                            .padding(bottom = 4.dp)
                            .fillMaxWidth(),
                        completeCodeBlock = hasEnd
                    )
                }
            }
        }

        MarkdownTokenTypes.TEXT -> {
            val text = node.getTextInNode(content)
            val block = rememberTextBlock(remember(text) { AnnotatedString(text) }, node.startOffset)
            Text(
                text = block.text,
                modifier = modifier.then(block.modifier),
                onTextLayout = block.onTextLayout,
            )
        }

        MarkdownElementTypes.HTML_BLOCK -> {
            val text = node.getTextInNode(content)
            OriginalBlockTheme {
                SimpleHtmlBlock(
                    html = text, modifier = modifier
                )
            }
        }

        // 其他类型的节点，递归处理子节点
        else -> {
            // 递归处理其他节点的子节点
            node.children.fastForEach { child ->
                MarkdownNode(
                    node = child, content = content, modifier = modifier, onClickCitation = onClickCitation
                )
            }
        }
    }
}

@Composable
private fun UnorderedListNode(
    node: ASTNode,
    content: String,
    modifier: Modifier = Modifier,
    onClickCitation: (String) -> Unit = {},
    level: Int = 0
) {
    val bulletStyle = when (level % 3) {
        0 -> "• "
        1 -> "◦ "
        else -> "▪ "
    }

    Column(
        modifier = modifier.padding(start = (level * 8).dp)
    ) {
        node.children.fastForEach { child ->
            if (child.type == MarkdownElementTypes.LIST_ITEM) {
                ListItemNode(
                    node = child,
                    content = content,
                    bulletText = bulletStyle,
                    onClickCitation = onClickCitation,
                    level = level
                )
            }
        }
    }
}

@Composable
private fun OrderedListNode(
    node: ASTNode,
    content: String,
    modifier: Modifier = Modifier,
    onClickCitation: (String) -> Unit = {},
    level: Int = 0
) {
    Column(modifier.padding(start = (level * 8).dp)) {
        var index = 1
        node.children.fastForEach { child ->
            if (child.type == MarkdownElementTypes.LIST_ITEM) {
                val numberText =
                    child.findChildOfTypeRecursive(MarkdownTokenTypes.LIST_NUMBER)?.getTextInNode(content) ?: "$index. "
                ListItemNode(
                    node = child,
                    content = content,
                    bulletText = numberText,
                    onClickCitation = onClickCitation,
                    level = level
                )
                index++
            }
        }
    }
}

@Composable
private fun ListItemNode(
    node: ASTNode, content: String, bulletText: String, onClickCitation: (String) -> Unit = {}, level: Int
) {
    Column {
        // 分离列表项的直接内容和嵌套列表
        val (directContent, nestedLists) = separateContentAndLists(node)
        // directContent 渲染处理
        if (directContent.isNotEmpty()) {
            Row {
                Text(
                    text = bulletText,
                    modifier = Modifier.alignByBaseline(),
                    color = MaterialTheme.colorScheme.primary,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    directContent.fastForEach { contentChild ->
                        MarkdownNode(
                            node = contentChild,
                            content = content,
                            onClickCitation = onClickCitation,
                            listLevel = level,
                        )
                    }
                }
            }
        }
        // nestedLists 渲染处理
        nestedLists.fastForEach { nestedList ->
            MarkdownNode(
                node = nestedList, content = content, onClickCitation = onClickCitation, listLevel = level + 1 // 增加层级
            )
        }
    }
}

// 分离列表项的直接内容和嵌套列表
private fun separateContentAndLists(listItemNode: ASTNode): Pair<List<ASTNode>, List<ASTNode>> {
    val directContent = mutableListOf<ASTNode>()
    val nestedLists = mutableListOf<ASTNode>()
    listItemNode.children.fastForEach { child ->
        when (child.type) {
            MarkdownElementTypes.UNORDERED_LIST, MarkdownElementTypes.ORDERED_LIST -> {
                nestedLists.add(child)
            }

            else -> {
                directContent.add(child)
            }
        }
    }
    return directContent to nestedLists
}

private class ParagraphRendered(
    val text: AnnotatedString,
    val inlineContents: Map<String, InlineTextContent>,
    val hasInlineMath: Boolean,
)

private fun String.replaceBreakTags() = if ('<' in this) replace(BREAK_LINE_REGEX, "\n") else this

@Composable
private fun PlainParagraph(text: String, hasNext: Boolean, body: ReadingBody?, start: Int) {
    val quoteStyle = rememberQuotedTextStyle()
    val findStyle = rememberFindHighlightStyle()
    val rendered = remember(text, quoteStyle, findStyle) {
        ParagraphRendered(
            text = AnnotatedString(text.replaceBreakTags()).withQuotedTextHighlight(quoteStyle).withFindHighlight(findStyle),
            inlineContents = emptyMap(),
            hasInlineMath = false,
        )
    }
    ParagraphText(rendered, hasNext, Modifier, rememberParagraphLayout(body, start), start)
}

@Composable
private fun Paragraph(
    node: ASTNode,
    content: String,
    trim: Boolean = false,
    onClickCitation: (String) -> Unit = {},
    modifier: Modifier,
    body: ReadingBody? = null,
) {
    // dumpAst(node, content)
    if (node.findChildOfTypeRecursive(MarkdownElementTypes.IMAGE, GFMElementTypes.BLOCK_MATH) != null) {
        FlowRow(modifier = modifier) {
            node.children.fastForEach { child ->
                MarkdownNode(
                    node = child, content = content, onClickCitation = onClickCitation
                )
            }
        }
        return
    }

    val paragraphText = node.getTextInNode(content)
    val latestOnClickCitation by rememberUpdatedState(onClickCitation)
    val colorScheme = MaterialTheme.colorScheme
    val enableLatexRendering = LocalSettings.current.displaySetting.enableLatexRendering
    val quoteStyle = rememberQuotedTextStyle()
    val findStyle = rememberFindHighlightStyle()

    val textStyle = LocalTextStyle.current
    val density = LocalDensity.current
    val latexColorArgb = LocalContentColor.current.toArgb()
    val rendered = remember(
        paragraphText,
        node.type,
        trim,
        enableLatexRendering,
        latexColorArgb,
        colorScheme,
        textStyle,
        density,
        quoteStyle,
        findStyle,
    ) {
        val localInlines = HashMap<String, InlineTextContent>(0)
        val annotatedString = buildAnnotatedString {
            node.children.fastForEach { child ->
                appendMarkdownNodeContent(
                    node = child,
                    content = content,
                    inlineContents = localInlines,
                    colorScheme = colorScheme,
                    onClickCitation = { latestOnClickCitation(it) },
                    style = textStyle,
                    density = density,
                    trim = trim,
                    enableLatexRendering = enableLatexRendering,
                    latexColorArgb = latexColorArgb,
                )
            }
        }.withQuotedTextHighlight(quoteStyle).withFindHighlight(findStyle)
        ParagraphRendered(
            text = annotatedString,
            inlineContents = if (localInlines.isEmpty()) emptyMap() else localInlines,
            hasInlineMath = enableLatexRendering && node.findChildOfTypeRecursive(GFMElementTypes.INLINE_MATH) != null,
        )
    }
    val hasNext = node.parent?.let { it.children.lastOrNull() !== node } == true
    ParagraphText(rendered, hasNext, modifier, rememberParagraphLayout(body, node.startOffset), node.startOffset)
}

private fun Modifier.trackPosition(paragraph: MessageTextLayout.Paragraph?): Modifier =
    if (paragraph == null) this else onPlaced { paragraph.coordinates = it }

@Composable
private fun ParagraphText(
    rendered: ParagraphRendered,
    hasNext: Boolean,
    modifier: Modifier,
    paragraph: MessageTextLayout.Paragraph?,
    start: Int,
) {
    val block = rememberTextBlock(rendered.text, start)
    FlowRow(
        modifier = modifier.then(
            if (hasNext) Modifier.padding(bottom = LocalTextStyle.current.fontSize.toDp() * LocalParagraphSpacingRatio.current)
            else Modifier
        )
    ) {
        Text(
            text = block.text,
            modifier = Modifier.trackPosition(paragraph).then(block.modifier),
            onTextLayout = {
                paragraph?.measured(it)
                block.onTextLayout(it)
            },
            inlineContent = rendered.inlineContents,
            softWrap = true,
            overflow = TextOverflow.Visible,
            style = LocalTextStyle.current.copy(
                lineHeight = if (rendered.hasInlineMath) TextUnit.Unspecified else LocalTextStyle.current.lineHeight
            )
        )
    }
}

@Composable
private fun TableNode(node: ASTNode, content: String, modifier: Modifier = Modifier) {
    // 提取表格的标题行和数据行
    val headerNode = node.children.find { it.type == GFMElementTypes.HEADER }
    val rowNodes = node.children.filter { it.type == GFMElementTypes.ROW }

    // 计算列数（从标题行获取）
    val columnCount = headerNode?.children?.count { it.type == GFMTokenTypes.CELL } ?: 0

    // 检查是否有足够的列来显示表格
    if (columnCount == 0) return

    // 提取表头单元格文本
    val headerCells =
        headerNode?.children?.filter { it.type == GFMTokenTypes.CELL }?.map { it.getTextInNode(content).trim() }
            ?: emptyList()

    // 提取所有行的数据
    val rows = rowNodes.map { rowNode ->
        rowNode.children.filter { it.type == GFMTokenTypes.CELL }.map { it.getTextInNode(content).trim() }
    }

    // 创建表头composable列表
    val headers = List(columnCount) { columnIndex ->
        @Composable {
            TextPath(node.startOffset, 0, columnIndex) {
                MarkdownBlock(
                    content = if (columnIndex < headerCells.size) headerCells[columnIndex] else "",
                )
            }
        }
    }

    // 创建行数据composable列表
    val rowComposables = rows.mapIndexed { rowIndex, rowData ->
        List(columnCount) { columnIndex ->
            @Composable {
                TextPath(node.startOffset, rowIndex + 1, columnIndex) {
                    MarkdownBlock(
                        content = if (columnIndex < rowData.size) rowData[columnIndex] else "",
                    )
                }
            }
        }
    }

    val clipboardManager = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // 表格原始markdown文本（用于复制）和CSV内容（用于下载）
    val tableMarkdown = remember(node, content) { node.getTextInNode(content).trim() }
    val tableCsv = remember(headerCells, rows) { buildTableCsv(headerCells, rows) }

    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        uri?.let {
            scope.launch {
                try {
                    context.contentResolver.openOutputStream(it)?.use { outputStream ->
                        outputStream.write(tableCsv.toByteArray())
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
    }

    // 渲染表格卡片（工具栏 + 表格）
    Column(
        modifier = modifier
            .padding(vertical = 8.dp)
            .clip(MaterialTheme.shapes.large)
            .border(BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), MaterialTheme.shapes.large)
            .background(if (LocalMessageShell.current == null) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surface)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.markdown_table_label),
                fontSize = 12.sp,
                lineHeight = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val iconSize = 16.dp
                val iconTint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)

                Icon(
                    imageVector = HugeIcons.Copy01,
                    contentDescription = stringResource(R.string.copy),
                    tint = iconTint,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .onClick {
                            scope.launch {
                                clipboardManager.setClipEntry(ClipEntry(ClipData.newPlainText("table", tableMarkdown)))
                            }
                        }
                        .padding(4.dp)
                        .size(iconSize)
                )

                Icon(
                    imageVector = HugeIcons.Download04,
                    contentDescription = stringResource(R.string.editor_font_download),
                    tint = iconTint,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .onClick {
                            createDocumentLauncher.launch(
                                "table_${
                                    Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
                                }.csv"
                            )
                        }
                        .padding(4.dp)
                        .size(iconSize)
                )
            }
        }
        // AMOLED 强劲模式下工具栏和表格同为纯黑，用分隔线分开
        if (LocalAmoledStrong.current) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        DataTable(
            headers = headers,
            rows = rowComposables,
            zebraStriping = LocalMessageShell.current != null,
            columnMinWidths = List(columnCount) { 80.dp },
            columnMaxWidths = List(columnCount) { 200.dp },
            outerBorder = null,
            shape = RectangleShape,
        )
    }
}

// 构建CSV内容，对包含逗号/引号/换行的字段进行转义
private fun buildTableCsv(headerCells: List<String>, rows: List<List<String>>): String {
    fun escape(field: String): String {
        return if (field.any { it == ',' || it == '"' || it == '\n' }) {
            "\"${field.replace("\"", "\"\"")}\""
        } else {
            field
        }
    }
    return buildString {
        appendLine(headerCells.joinToString(",") { escape(it) })
        rows.forEach { row ->
            appendLine(row.joinToString(",") { escape(it) })
        }
    }
}

private fun AnnotatedString.Builder.appendMarkdownNodeContent(
    node: ASTNode,
    content: String,
    trim: Boolean = false,
    inlineContents: MutableMap<String, InlineTextContent>,
    colorScheme: ColorScheme,
    density: Density,
    style: TextStyle,
    enableLatexRendering: Boolean = true,
    latexColorArgb: Int = 0,
    onClickCitation: (String) -> Unit = {},
) {
    when {
        node.type == MarkdownTokenTypes.BLOCK_QUOTE -> {}

        node.type == GFMTokenTypes.GFM_AUTOLINK -> {
            val link = node.getTextInNode(content)
            withLink(LinkAnnotation.Url(link)) {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(link)
                }
            }
        }

        node is LeafASTNode -> {
            val text = node.getTextInNode(content)
            append((if (trim) text.trim() else text).replaceBreakTags())
        }

        node.type == MarkdownElementTypes.EMPH -> {
            withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                node.children.trim(MarkdownTokenTypes.EMPH, 1).fastForEach {
                    appendMarkdownNodeContent(
                        node = it,
                        content = content,
                        inlineContents = inlineContents,
                        colorScheme = colorScheme,
                        density = density,
                        style = style,
                        enableLatexRendering = enableLatexRendering,
                        latexColorArgb = latexColorArgb,
                        onClickCitation = onClickCitation
                    )
                }
            }
        }

        node.type == MarkdownElementTypes.STRONG -> {
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                node.children.trim(MarkdownTokenTypes.EMPH, 2).fastForEach {
                    appendMarkdownNodeContent(
                        node = it,
                        content = content,
                        inlineContents = inlineContents,
                        colorScheme = colorScheme,
                        density = density,
                        style = style,
                        enableLatexRendering = enableLatexRendering,
                        latexColorArgb = latexColorArgb,
                        onClickCitation = onClickCitation
                    )
                }
            }
        }

        node.type == GFMElementTypes.STRIKETHROUGH -> {
            withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                node.children.trim(GFMTokenTypes.TILDE, 2).fastForEach {
                    appendMarkdownNodeContent(
                        node = it,
                        content = content,
                        inlineContents = inlineContents,
                        colorScheme = colorScheme,
                        density = density,
                        style = style,
                        enableLatexRendering = enableLatexRendering,
                        latexColorArgb = latexColorArgb,
                        onClickCitation = onClickCitation
                    )
                }
            }
        }

        node.type == MarkdownElementTypes.INLINE_LINK -> {
            val linkDest =
                node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_DESTINATION)?.getTextInNode(content)
                    ?.trim()
                    ?.removeSurrounding("<", ">")
                    ?.trim() ?: ""
            val linkText = node.findChildOfTypeRecursive(MarkdownElementTypes.LINK_TEXT)?.getTextInNode(content)
                ?.trim { it == '[' || it == ']' } ?: linkDest
            if (linkText.startsWith("citation,")) {
                // 如果是引用，则特殊处理
                val domain = linkText.substringAfter("citation,")
                val id = linkDest
                if (id.length == 6) {
                    inlineContents.putIfAbsent(
                        "citation:$linkDest", InlineTextContent(
                            placeholder = Placeholder(
                                width = (domain.length * 7).sp,
                                height = 1.em,
                                placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                            ), children = {
                                Box(
                                    modifier = Modifier
                                        .clickable {
                                            onClickCitation(id.trim())
                                        }
                                        .fillMaxSize()
                                        .clip(CircleShape)
                                        .background(colorScheme.tertiaryContainer),
                                    contentAlignment = Alignment.Center) {
                                    Text(
                                        text = domain,
                                        modifier = Modifier.wrapContentSize(),
                                        style = TextStyle(
                                            fontSize = 10.sp,
                                            lineHeight = 10.sp,
                                            fontFamily = JetbrainsMono,
                                            color = colorScheme.onTertiaryContainer,
                                            fontWeight = FontWeight.Medium
                                        ),
                                    )
                                }
                            })
                    )
                    appendInlineContent("citation:$linkDest")
                }
            } else {
                withLink(LinkAnnotation.Url(linkDest)) {
                    withStyle(
                        SpanStyle(
                            color = colorScheme.primary, textDecoration = TextDecoration.Underline
                        )
                    ) {
                        append(linkText)
                    }
                }
            }
        }

        node.type == MarkdownElementTypes.AUTOLINK -> {
            val links = node.children.trim(MarkdownTokenTypes.LT, 1).trim(MarkdownTokenTypes.GT, 1)
            links.fastForEach { link ->
                withLink(LinkAnnotation.Url(link.getTextInNode(content))) {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        append(link.getTextInNode(content))
                    }
                }
            }
        }

        node.type == MarkdownElementTypes.CODE_SPAN -> {
            val code = node.getTextInNode(content).trim('`')
            withStyle(
                SpanStyle(
                    fontFamily = JetbrainsMono,
                    fontFeatureSettings = "'calt' 0, 'liga' 0, 'clig' 0",
                    fontSize = 0.9.em,
                    color = colorScheme.primary,
                )
            ) {
                withAnnotation(QUOTE_HIGHLIGHT_SKIP_TAG, "") {
                    append(' ')
                    append(code)
                    append(' ')
                }
            }
        }

        node.type == GFMElementTypes.INLINE_MATH -> {
            val formula = node.getTextInNode(content)
            if (enableLatexRendering) withSource(formula) {
                val fontSizePx = with(density) { style.fontSize.toPx() }
                // 将过长的行内公式按顶层运算符水平拆分为多段，每段最大宽度限制为字号的两倍，
                // 使其能在文本流中换行，避免单体公式超出可用宽度被挤出屏幕
                val drawables = splitLatex(
                    latex = formula,
                    maxWidthPx = fontSizePx * 2,
                    fontSize = fontSizePx,
                    color = latexColorArgb,
                )
                if (drawables.isEmpty()) {
                    // 拆分失败时回退为单体内联渲染，直接复用单次缓存构建避免二次构建 JLatexMathDrawable
                    val singleDrawable = getLatexDrawable(
                        latex = formula,
                        fontSize = fontSizePx,
                        color = latexColorArgb,
                        background = Color.Transparent.toArgb(),
                    )
                    if (singleDrawable != null) {
                        val key = "latex:single:${formula.hashCode()}"
                        appendInlineContent(key, "[Latex]")
                        val (width, height) = with(density) {
                            singleDrawable.bounds.width().toSp() to singleDrawable.bounds.height().toSp()
                        }
                        inlineContents.putIfAbsent(
                            key,
                            InlineTextContent(
                                placeholder = Placeholder(
                                    width = width,
                                    height = height,
                                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                                ),
                                children = {
                                    LatexDrawable(drawable = singleDrawable)
                                },
                            ),
                        )
                    } else {
                        withStyle(
                            SpanStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 0.95.em,
                            )
                        ) {
                            append(formula)
                        }
                    }
                } else {
                    drawables.forEachIndexed { index, drawable ->
                        // 段间插入零宽空格，提供换行点
                        if (index > 0) append('\u200B')
                        val key = "latex:${formula.hashCode()}:$index"
                        appendInlineContent(key, "[Latex]")
                        val (width, height) = with(density) {
                            drawable.bounds.width().toSp() to drawable.bounds.height().toSp()
                        }
                        inlineContents.putIfAbsent(
                            key, InlineTextContent(
                                placeholder = Placeholder(
                                    width = width,
                                    height = height,
                                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter
                                ), children = {
                                    LatexDrawable(drawable = drawable)
                                })
                        )
                    }
                }
            } else {
                // 禁用 LaTeX 渲染时，以等宽字体显示原始公式
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 0.95.em,
                    )
                ) {
                    append(formula)
                }
            }
        }

        // 其他类型继续递归处理
        else -> {
            node.children.fastForEach {
                appendMarkdownNodeContent(
                    node = it,
                    content = content,
                    inlineContents = inlineContents,
                    colorScheme = colorScheme,
                    density = density,
                    style = style,
                    enableLatexRendering = enableLatexRendering,
                    latexColorArgb = latexColorArgb,
                    onClickCitation = onClickCitation
                )
            }
        }
    }
}

private fun ASTNode.getTextInNode(text: String): String {
    return text.substring(startOffset, endOffset)
}

private fun ASTNode.getTextInNode(text: String, type: IElementType): String {
    var startOffset = -1
    var endOffset = -1
    children.fastForEach {
        if (it.type == type) {
            if (startOffset == -1) {
                startOffset = it.startOffset
            }
            endOffset = it.endOffset
        }
    }
    if (startOffset == -1 || endOffset == -1) {
        return ""
    }
    return text.substring(startOffset, endOffset)
}

private fun ASTNode.findChildOfTypeRecursive(vararg types: IElementType): ASTNode? {
    if (this.type in types) return this
    for (child in children) {
        val result = child.findChildOfTypeRecursive(*types)
        if (result != null) return result
    }
    return null
}

private fun ASTNode.traverseChildren(
    action: (ASTNode) -> Unit
) {
    children.fastForEach { child ->
        action(child)
        child.traverseChildren(action)
    }
}

private fun List<ASTNode>.trim(type: IElementType, size: Int): List<ASTNode> {
    if (this.isEmpty() || size <= 0) return this
    var start = 0
    var end = this.size
    // 从头裁剪
    var trimmed = 0
    while (start < end && trimmed < size && this[start].type == type) {
        start++
        trimmed++
    }
    // 从尾裁剪
    trimmed = 0
    while (end > start && trimmed < size && this[end - 1].type == type) {
        end--
        trimmed++
    }
    return this.subList(start, end)
}

/** 开启「引号内文字高亮」时用主题色标出引号括起来的文字，关闭时为 null */
@Composable
internal fun rememberQuotedTextStyle(): SpanStyle? {
    val enabled = LocalSettings.current.displaySetting.enableQuoteHighlight
    val color = MaterialTheme.colorScheme.tertiary
    return remember(enabled, color) { if (enabled) SpanStyle(color = color) else null }
}

package me.rerere.rikkihub.ui.floating

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.ui.theme.JetbrainsMono
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.LeafASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.MarkdownParser
import java.util.Collections
import me.rerere.rikkihub.ui.components.richtext.hasLongProseLine
import me.rerere.rikkihub.ui.components.ui.rememberLongLineText

private const val SYNC_PARSE_LIMIT = 6_000
private const val STREAM_PARSE_THROTTLE_MS = 40L
private const val AST_CACHE_MAX_ENTRIES = 96

private val gfmFlavour by lazy {
    GFMFlavourDescriptor(makeHttpsAutoLinks = true, useSafeLinks = true)
}

private val astCache: MutableMap<String, ASTNode> = Collections.synchronizedMap(
    object : LinkedHashMap<String, ASTNode>(AST_CACHE_MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ASTNode>?): Boolean =
            size > AST_CACHE_MAX_ENTRIES
    }
)

internal fun clearFloatingMarkdownCache() {
    astCache.clear()
}

internal fun isFloatingMarkdownCached(content: String): Boolean = astCache.containsKey(content)

/** 解析 GFM AST 并按需缓存；每次新建 [MarkdownParser] 以免共享可变解析状态引发并发问题。 */
internal fun parseFloatingMarkdownAst(content: String, cacheable: Boolean = true): ASTNode {
    astCache[content]?.let { return it }
    val root = MarkdownParser(gfmFlavour).buildMarkdownTreeFromString(content)
    if (cacheable && content.length <= SYNC_PARSE_LIMIT * 2) {
        astCache[content] = root
    }
    return root
}

/**
 * 悬浮窗专用轻量 Markdown 渲染器：
 * 无 ActivityResultLauncher / NavController / Toaster / WebView 依赖；
 * [interactiveLinks] 为 false 时不挂载任何点击或选区手势，确保轻点直接穿透到外层打开全文面板。
 */
@Composable
internal fun FloatingMarkdown(
    content: String,
    isStreaming: Boolean,
    interactiveLinks: Boolean,
    modifier: Modifier = Modifier,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    textColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    if (content.isEmpty()) return
    if (remember(content) { hasLongProseLine(content) }) {
        Text(text = rememberLongLineText(content), style = textStyle, color = textColor, modifier = modifier)
        return
    }
    val syncRoot = remember(content, isStreaming) {
        astCache[content] ?: if (!isStreaming && content.length <= SYNC_PARSE_LIMIT) {
            runCatching { parseFloatingMarkdownAst(content, cacheable = true) }.getOrNull()
        } else {
            null
        }
    }
    var asyncState by remember { mutableStateOf<Pair<String, ASTNode>?>(null) }
    val latestContent by rememberUpdatedState(content)
    val latestStreaming by rememberUpdatedState(isStreaming)

    LaunchedEffect(Unit) {
        snapshotFlow { latestContent to latestStreaming }
            .distinctUntilChanged()
            .conflate()
            .collect { (source, streaming) ->
                if (astCache[source] != null || (!streaming && source.length <= SYNC_PARSE_LIMIT)) {
                    val parsed = runCatching { parseFloatingMarkdownAst(source, cacheable = !streaming) }.getOrNull()
                    if (parsed != null) {
                        asyncState = source to parsed
                    } else if (latestContent == source) {
                        asyncState = null
                    }
                } else {
                    val parsed = withContext(Dispatchers.Default) {
                        runCatching { parseFloatingMarkdownAst(source, cacheable = !streaming) }.getOrNull()
                    }
                    if (parsed != null) {
                        asyncState = source to parsed
                    } else if (latestContent == source) {
                        asyncState = null
                    }
                    if (streaming) delay(STREAM_PARSE_THROTTLE_MS)
                }
            }
    }

    val effectivePair = when {
        syncRoot != null -> content to syncRoot
        asyncState != null && (
            asyncState!!.first == content ||
                (isStreaming && asyncState!!.first.isNotEmpty() && content.startsWith(asyncState!!.first))
            ) -> asyncState
        else -> null
    }

    if (effectivePair == null) {
        Text(
            text = rememberLongLineText(content),
            style = textStyle,
            color = textColor,
            modifier = modifier,
        )
        return
    }

    val (astSource, root) = effectivePair
    val colorScheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        root.children.fastForEach { child ->
            FloatingMarkdownBlock(
                node = child,
                source = astSource,
                baseStyle = textStyle,
                textColor = textColor,
                colorScheme = colorScheme,
                interactiveLinks = interactiveLinks,
                context = context,
            )
        }
    }
}

@Composable
private fun FloatingMarkdownBlock(
    node: ASTNode,
    source: String,
    baseStyle: TextStyle,
    textColor: Color,
    colorScheme: ColorScheme,
    interactiveLinks: Boolean,
    context: Context,
    listLevel: Int = 0,
) {
    when (node.type) {
        MarkdownTokenTypes.EOL -> Unit

        MarkdownElementTypes.PARAGRAPH -> {
            FloatingInlineText(
                nodes = node.children,
                source = source,
                style = baseStyle,
                color = textColor,
                colorScheme = colorScheme,
                interactiveLinks = interactiveLinks,
                context = context,
            )
        }

        MarkdownElementTypes.ATX_1,
        MarkdownElementTypes.ATX_2,
        MarkdownElementTypes.ATX_3,
        MarkdownElementTypes.ATX_4,
        MarkdownElementTypes.ATX_5,
        MarkdownElementTypes.ATX_6,
        MarkdownElementTypes.SETEXT_1,
        MarkdownElementTypes.SETEXT_2 -> {
            val scale = when (node.type) {
                MarkdownElementTypes.ATX_1, MarkdownElementTypes.SETEXT_1 -> 1.24f
                MarkdownElementTypes.ATX_2, MarkdownElementTypes.SETEXT_2 -> 1.16f
                MarkdownElementTypes.ATX_3 -> 1.10f
                else -> 1.04f
            }
            val inlineNodes = when (node.type) {
                MarkdownElementTypes.SETEXT_1, MarkdownElementTypes.SETEXT_2 ->
                    node.children.filter { it.type == MarkdownTokenTypes.SETEXT_CONTENT }
                else ->
                    node.children.filter { it.type == MarkdownTokenTypes.ATX_CONTENT }
            }
            FloatingInlineText(
                nodes = inlineNodes.ifEmpty { node.children },
                source = source,
                style = baseStyle.copy(
                    fontSize = baseStyle.fontSize * scale,
                    lineHeight = if (baseStyle.lineHeight != androidx.compose.ui.unit.TextUnit.Unspecified) {
                        baseStyle.lineHeight * scale
                    } else {
                        androidx.compose.ui.unit.TextUnit.Unspecified
                    },
                    fontWeight = FontWeight.SemiBold,
                ),
                color = textColor,
                colorScheme = colorScheme,
                interactiveLinks = interactiveLinks,
                context = context,
                trim = true,
                modifier = Modifier.padding(top = 2.dp),
            )
        }

        MarkdownElementTypes.UNORDERED_LIST -> {
            val bullet = when (listLevel % 3) {
                0 -> "•"
                1 -> "◦"
                else -> "▪"
            }
            Column(
                modifier = Modifier.padding(start = (listLevel * 10).dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                node.children.fastForEach { child ->
                    if (child.type == MarkdownElementTypes.LIST_ITEM) {
                        FloatingListItem(
                            node = child,
                            source = source,
                            marker = bullet,
                            baseStyle = baseStyle,
                            textColor = textColor,
                            colorScheme = colorScheme,
                            interactiveLinks = interactiveLinks,
                            context = context,
                            listLevel = listLevel,
                        )
                    }
                }
            }
        }

        MarkdownElementTypes.ORDERED_LIST -> {
            Column(
                modifier = Modifier.padding(start = (listLevel * 10).dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                var index = 1
                node.children.fastForEach { child ->
                    if (child.type == MarkdownElementTypes.LIST_ITEM) {
                        val number = child.children.firstOrNull { it.type == MarkdownTokenTypes.LIST_NUMBER }
                            ?.safeText(source)?.trim() ?: "$index."
                        FloatingListItem(
                            node = child,
                            source = source,
                            marker = number,
                            baseStyle = baseStyle,
                            textColor = textColor,
                            colorScheme = colorScheme,
                            interactiveLinks = interactiveLinks,
                            context = context,
                            listLevel = listLevel,
                        )
                        index++
                    }
                }
            }
        }

        MarkdownElementTypes.BLOCK_QUOTE -> {
            val barColor = colorScheme.primary.copy(alpha = 0.6f)
            val bgColor = colorScheme.surfaceContainerHighest.copy(alpha = 0.25f)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(4.dp))
                    .background(bgColor)
                    .drawBehind {
                        drawRect(color = barColor, size = androidx.compose.ui.geometry.Size(2.5.dp.toPx(), size.height))
                    }
                    .padding(start = 10.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                node.children.fastForEach { child ->
                    if (child.type != MarkdownTokenTypes.BLOCK_QUOTE) {
                        FloatingMarkdownBlock(
                            node = child,
                            source = source,
                            baseStyle = baseStyle.copy(fontStyle = FontStyle.Italic),
                            textColor = colorScheme.onSurfaceVariant,
                            colorScheme = colorScheme,
                            interactiveLinks = interactiveLinks,
                            context = context,
                            listLevel = listLevel,
                        )
                    }
                }
            }
        }

        MarkdownElementTypes.CODE_FENCE -> {
            val contentStartIndex = node.children.indexOfFirst { it.type == MarkdownTokenTypes.CODE_FENCE_CONTENT }
            val code = if (contentStartIndex != -1) {
                val eol = node.children.subList(0, contentStartIndex).findLast { it.type == MarkdownTokenTypes.EOL }
                val end = node.children.findLast { it.type == MarkdownTokenTypes.CODE_FENCE_CONTENT }
                if (eol != null && end != null && eol.endOffset <= end.endOffset) {
                    source.substring(eol.endOffset, end.endOffset).trimIndent()
                } else {
                    node.children.filter { it.type == MarkdownTokenTypes.CODE_FENCE_CONTENT }
                        .joinToString("\n") { it.safeText(source) }.trimIndent()
                }
            } else ""
            val lang = node.children.firstOrNull { it.type == MarkdownTokenTypes.FENCE_LANG }
                ?.safeText(source)?.trim().orEmpty()
            FloatingCodeBox(code = code, language = lang, colorScheme = colorScheme)
        }

        MarkdownElementTypes.CODE_BLOCK -> {
            FloatingCodeBox(code = node.safeText(source).trimIndent(), language = "", colorScheme = colorScheme)
        }

        MarkdownTokenTypes.HORIZONTAL_RULE -> {
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 4.dp),
                thickness = 0.5.dp,
                color = colorScheme.outlineVariant,
            )
        }

        GFMElementTypes.TABLE -> {
            FloatingMarkdownTable(
                node = node,
                source = source,
                baseStyle = baseStyle,
                textColor = textColor,
                colorScheme = colorScheme,
                interactiveLinks = interactiveLinks,
                context = context,
            )
        }

        else -> {
            if (node.children.isEmpty()) {
                val raw = node.safeText(source).trim()
                if (raw.isNotEmpty()) {
                    Text(text = raw, style = baseStyle, color = textColor)
                }
            } else {
                node.children.fastForEach { child ->
                    FloatingMarkdownBlock(
                        node = child,
                        source = source,
                        baseStyle = baseStyle,
                        textColor = textColor,
                        colorScheme = colorScheme,
                        interactiveLinks = interactiveLinks,
                        context = context,
                        listLevel = listLevel,
                    )
                }
            }
        }
    }
}

@Composable
private fun FloatingListItem(
    node: ASTNode,
    source: String,
    marker: String,
    baseStyle: TextStyle,
    textColor: Color,
    colorScheme: ColorScheme,
    interactiveLinks: Boolean,
    context: Context,
    listLevel: Int,
) {
    val direct = mutableListOf<ASTNode>()
    val nested = mutableListOf<ASTNode>()
    var checkboxText: String? = null
    node.children.fastForEach { child ->
        when (child.type) {
            MarkdownElementTypes.UNORDERED_LIST, MarkdownElementTypes.ORDERED_LIST -> nested.add(child)
            GFMTokenTypes.CHECK_BOX -> checkboxText = if (child.safeText(source).trim().equals("[x]", ignoreCase = true)) "☑" else "☐"
            MarkdownTokenTypes.LIST_BULLET, MarkdownTokenTypes.LIST_NUMBER, MarkdownTokenTypes.WHITE_SPACE, MarkdownTokenTypes.EOL -> Unit
            else -> direct.add(child)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (direct.isNotEmpty() || checkboxText != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = checkboxText ?: marker,
                    style = baseStyle.copy(fontWeight = FontWeight.Medium),
                    color = colorScheme.primary,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    direct.fastForEach { child ->
                        FloatingMarkdownBlock(
                            node = child,
                            source = source,
                            baseStyle = baseStyle,
                            textColor = textColor,
                            colorScheme = colorScheme,
                            interactiveLinks = interactiveLinks,
                            context = context,
                            listLevel = listLevel,
                        )
                    }
                }
            }
        }
        nested.fastForEach { child ->
            FloatingMarkdownBlock(
                node = child,
                source = source,
                baseStyle = baseStyle,
                textColor = textColor,
                colorScheme = colorScheme,
                interactiveLinks = interactiveLinks,
                context = context,
                listLevel = listLevel + 1,
            )
        }
    }
}

@Composable
private fun FloatingCodeBox(code: String, language: String, colorScheme: ColorScheme) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(colorScheme.surfaceContainerLowest.copy(alpha = 0.85f))
            .border(0.5.dp, colorScheme.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (language.isNotEmpty()) {
            Text(
                text = language,
                fontFamily = JetbrainsMono,
                fontSize = 10.sp,
                lineHeight = 12.sp,
                color = colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = rememberLongLineText(code),
            fontFamily = JetbrainsMono,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            color = colorScheme.onSurface,
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        )
    }
}

@Composable
private fun FloatingMarkdownTable(
    node: ASTNode,
    source: String,
    baseStyle: TextStyle,
    textColor: Color,
    colorScheme: ColorScheme,
    interactiveLinks: Boolean,
    context: Context,
) {
    val header = node.children.firstOrNull { it.type == GFMElementTypes.HEADER }
    val rows = node.children.filter { it.type == GFMElementTypes.ROW }
    val allRows = listOfNotNull(header) + rows
    if (allRows.isEmpty()) return
    val columnCount = allRows.maxOf { row -> row.children.count { it.type == GFMTokenTypes.CELL } }.coerceAtLeast(1)
    val cellStyle = baseStyle.copy(fontSize = 12.sp, lineHeight = 16.sp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .clip(RoundedCornerShape(6.dp))
            .border(0.5.dp, colorScheme.outlineVariant, RoundedCornerShape(6.dp)),
    ) {
        allRows.forEachIndexed { rowIndex, rowNode ->
            val isHeader = rowNode === header
            val cells = rowNode.children.filter { it.type == GFMTokenTypes.CELL }
            if (rowIndex > 0) {
                HorizontalDivider(thickness = 0.5.dp, color = colorScheme.outlineVariant)
            }
            Row(
                modifier = Modifier.background(
                    if (isHeader) colorScheme.surfaceContainerHighest.copy(alpha = 0.5f) else Color.Transparent,
                ),
            ) {
                for (col in 0 until columnCount) {
                    val cell = cells.getOrNull(col)
                    Box(
                        modifier = Modifier
                            .widthIn(min = 64.dp, max = 180.dp)
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    ) {
                        if (cell != null) {
                            FloatingInlineText(
                                nodes = cell.children,
                                source = source,
                                style = if (isHeader) cellStyle.copy(fontWeight = FontWeight.SemiBold) else cellStyle,
                                color = textColor,
                                colorScheme = colorScheme,
                                interactiveLinks = interactiveLinks,
                                context = context,
                                trim = true,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FloatingInlineText(
    nodes: List<ASTNode>,
    source: String,
    style: TextStyle,
    color: Color,
    colorScheme: ColorScheme,
    interactiveLinks: Boolean,
    context: Context,
    modifier: Modifier = Modifier,
    trim: Boolean = false,
) {
    val annotated = remember(nodes, source, colorScheme, interactiveLinks, trim) {
        buildAnnotatedString {
            nodes.fastForEach { child ->
                appendFloatingInline(
                    node = child,
                    source = source,
                    colorScheme = colorScheme,
                    interactiveLinks = interactiveLinks,
                    context = context,
                    trim = trim,
                )
            }
        }
    }
    if (annotated.isEmpty()) return
    Text(
        text = annotated,
        style = style,
        color = color,
        modifier = modifier,
    )
}

private fun AnnotatedString.Builder.appendFloatingInline(
    node: ASTNode,
    source: String,
    colorScheme: ColorScheme,
    interactiveLinks: Boolean,
    context: Context,
    trim: Boolean = false,
) {
    when {
        node.type == MarkdownTokenTypes.EOL -> append('\n')
        node.type == MarkdownTokenTypes.HARD_LINE_BREAK -> append('\n')

        node.type == GFMTokenTypes.GFM_AUTOLINK -> {
            val link = node.safeText(source)
            appendLinkText(link, link, colorScheme, interactiveLinks, context)
        }

        node.type == MarkdownElementTypes.AUTOLINK -> {
            val link = node.safeText(source).trim('<', '>')
            appendLinkText(link, link, colorScheme, interactiveLinks, context)
        }

        node.type == MarkdownElementTypes.INLINE_LINK -> {
            val dest = node.findChildRecursive(MarkdownElementTypes.LINK_DESTINATION)?.safeText(source).orEmpty()
            val label = node.findChildRecursive(MarkdownElementTypes.LINK_TEXT)?.safeText(source)
                ?.trim('[', ']')?.takeIf { it.isNotEmpty() } ?: dest
            if (label.startsWith("citation,")) {
                withStyle(SpanStyle(color = colorScheme.primary, fontSize = 0.85.em, fontWeight = FontWeight.Medium)) {
                    append("[${label.substringAfter("citation,")}]")
                }
            } else {
                appendLinkText(label, dest, colorScheme, interactiveLinks, context)
            }
        }

        node.type == MarkdownElementTypes.IMAGE -> {
            val alt = node.findChildRecursive(MarkdownElementTypes.LINK_TEXT)?.safeText(source)?.trim('[', ']').orEmpty()
            withStyle(SpanStyle(color = colorScheme.onSurfaceVariant)) {
                append(if (alt.isNotBlank()) "[$alt]" else "[Image]")
            }
        }

        node.type == MarkdownElementTypes.EMPH -> {
            withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                node.children.trimEdge(MarkdownTokenTypes.EMPH, 1).fastForEach {
                    appendFloatingInline(it, source, colorScheme, interactiveLinks, context)
                }
            }
        }

        node.type == MarkdownElementTypes.STRONG -> {
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                node.children.trimEdge(MarkdownTokenTypes.EMPH, 2).fastForEach {
                    appendFloatingInline(it, source, colorScheme, interactiveLinks, context)
                }
            }
        }

        node.type == GFMElementTypes.STRIKETHROUGH -> {
            withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                node.children.trimEdge(GFMTokenTypes.TILDE, 2).fastForEach {
                    appendFloatingInline(it, source, colorScheme, interactiveLinks, context)
                }
            }
        }

        node.type == MarkdownElementTypes.CODE_SPAN -> {
            val code = node.safeText(source).trim('`')
            withStyle(
                SpanStyle(
                    fontFamily = JetbrainsMono,
                    fontSize = 0.9.em,
                    color = colorScheme.primary,
                    background = colorScheme.surfaceContainerHighest.copy(alpha = 0.65f),
                )
            ) {
                append(' ')
                append(code)
                append(' ')
            }
        }

        node is LeafASTNode -> {
            val raw = node.safeText(source)
            append(if (trim) raw.trim() else raw)
        }

        else -> {
            node.children.fastForEach {
                appendFloatingInline(it, source, colorScheme, interactiveLinks, context, trim)
            }
        }
    }
}

private fun AnnotatedString.Builder.appendLinkText(
    label: String,
    destination: String,
    colorScheme: ColorScheme,
    interactiveLinks: Boolean,
    context: Context,
) {
    val spanStyle = SpanStyle(color = colorScheme.primary, textDecoration = TextDecoration.Underline)
    if (interactiveLinks && destination.isNotBlank()) {
        withLink(
            LinkAnnotation.Clickable(
                tag = destination,
                styles = TextLinkStyles(style = spanStyle),
            ) {
                openOverlayLinkSafely(context, destination)
            }
        ) {
            append(label)
        }
    } else {
        withStyle(spanStyle) {
            append(label)
        }
    }
}

private fun openOverlayLinkSafely(context: Context, url: String) {
    val trimmed = url.trim()
    if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
        return
    }
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, trimmed.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

private fun ASTNode.safeText(source: String): String {
    val s = startOffset.coerceIn(0, source.length)
    val e = endOffset.coerceIn(s, source.length)
    return source.substring(s, e)
}

private fun ASTNode.findChildRecursive(type: IElementType): ASTNode? {
    if (this.type == type) return this
    for (child in children) {
        child.findChildRecursive(type)?.let { return it }
    }
    return null
}

private fun List<ASTNode>.trimEdge(type: IElementType, count: Int): List<ASTNode> {
    if (isEmpty() || count <= 0) return this
    var start = 0
    var end = size
    var trimmed = 0
    while (start < end && trimmed < count && this[start].type == type) {
        start++
        trimmed++
    }
    trimmed = 0
    while (end > start && trimmed < count && this[end - 1].type == type) {
        end--
        trimmed++
    }
    return subList(start, end)
}

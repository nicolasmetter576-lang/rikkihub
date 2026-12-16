package me.rerere.rikkihub.ui.components.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import me.rerere.rikkihub.ui.pages.extensions.workspace.workspaceQuote
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.richtext.withFindHighlight
import me.rerere.rikkihub.ui.pages.extensions.workspace.WORKSPACE_FIND_LIMIT
import me.rerere.rikkihub.ui.pages.extensions.workspace.workspaceFindMatches
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.ReadingSurface
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.ui.pages.extensions.workspace.rememberReadingSelection
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.runtime.CompositionLocalProvider
import me.rerere.rikkihub.ui.pages.extensions.workspace.readingFieldSelectionColors

@Composable
internal fun SearchableText(
    body: String?,
    query: String,
    onQuery: (String) -> Unit,
    tagPrefix: String,
    onQuote: ((String) -> Unit)? = null,
    scene: ReadingScene? = null,
    chunkHeader: (@Composable (page: Int, count: Int, part: String) -> Unit)? = null,
) {
    val hit = textSearchField(body, query, onQuery, tagPrefix)
    MatchedText(body, query, hit, tagPrefix, onQuote, scene, chunkHeader = chunkHeader)
}

@Composable
internal fun textSearchField(body: String?, query: String, onQuery: (String) -> Unit, tagPrefix: String): Int? {
    var index by remember(body, query) { mutableIntStateOf(0) }
    var matches by remember(body, query) { mutableStateOf(IntArray(0)) }
    LaunchedEffect(body, query) {
        if (body == null || query.isBlank()) return@LaunchedEffect
        delay(150)
        matches = withContext(Dispatchers.Default) { workspaceFindMatches(body, query, caseSensitive = false) }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = query, onValueChange = onQuery, singleLine = true,
            placeholder = { Text(stringResource(R.string.workspace_find_hint), style = MaterialTheme.typography.bodySmall) },
            textStyle = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f).testTag("${tagPrefix}_find"),
        )
        if (query.isNotBlank()) {
            Text(
                if (matches.isEmpty()) stringResource(R.string.workspace_find_none)
                else stringResource(R.string.workspace_find_count, index + 1, matches.size) +
                    if (matches.size == WORKSPACE_FIND_LIMIT) "+" else "",
                style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(start = AppSpacing.xs),
            )
            IconButton(onClick = { index = (index - 1).mod(matches.size) }, enabled = matches.isNotEmpty()) {
                Icon(HugeIcons.ArrowUp01, stringResource(R.string.chat_find_previous), Modifier.size(20.dp))
            }
            IconButton(onClick = { index = (index + 1).mod(matches.size) }, enabled = matches.isNotEmpty()) {
                Icon(HugeIcons.ArrowDown01, stringResource(R.string.chat_find_next), Modifier.size(20.dp))
            }
        }
    }
    return matches.getOrNull(index)
}

@Composable
internal fun MatchedText(
    body: String?,
    query: String,
    hit: Int?,
    tagPrefix: String,
    onQuote: ((String) -> Unit)? = null,
    scene: ReadingScene? = null,
    contextLines: Int = 0,
    chunkHeader: (@Composable (page: Int, count: Int, part: String) -> Unit)? = null,
) {
    val state = rememberLazyListState()
    if (body == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    fun boundary(index: Int): Int {
        val offset = (index * TEXT_CHARS).coerceAtMost(body.length)
        return if (offset in 1 until body.length && body[offset].isLowSurrogate()) offset - 1 else offset
    }
    val target = if (hit == null) 0 else {
        val page = hit / TEXT_CHARS
        if (hit >= boundary(page + 1)) page + 1 else page
    }
    var lineTop by remember(body, hit) { mutableIntStateOf(0) }
    LaunchedEffect(body, hit, lineTop) { state.scrollToItem(target, lineTop) }
    val renderBody: @Composable () -> Unit = {
        val highlight = query.takeIf { it.isNotBlank() }?.let {
            it to SpanStyle(background = MaterialTheme.colorScheme.tertiaryContainer, color = MaterialTheme.colorScheme.onTertiaryContainer)
        }
        val selectedStyle = SpanStyle(background = MaterialTheme.colorScheme.primary, color = MaterialTheme.colorScheme.onPrimary)
        val count = ((body.length + TEXT_CHARS - 1) / TEXT_CHARS).coerceAtLeast(1)
        LazyColumn(
            Modifier.fillMaxWidth().fillMaxHeight().testTag("${tagPrefix}_text"),
            state = state,
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xxs),
        ) {
            items(count) { i ->
                val start = boundary(i)
                val part = remember(i, body) { body.substring(start, boundary(i + 1)) }
                var layout by remember(part) { mutableStateOf<TextLayoutResult?>(null) }
                if (hit != null && i == target) {
                    LaunchedEffect(hit, layout) {
                        val result = layout ?: return@LaunchedEffect
                        lineTop = result.getLineTop((result.getLineForOffset(hit - start) - contextLines).coerceAtLeast(0)).toInt()
                    }
                }
                if (count > 1) chunkHeader?.invoke(i + 1, count, part)
                if (onQuote != null && query.isBlank()) {
                    val text = remember(part) { TextFieldState(part) }
                    CompositionLocalProvider(LocalTextSelectionColors provides if (scene == null) LocalTextSelectionColors.current else readingFieldSelectionColors()) {
                        BasicTextField(
                            state = text, readOnly = true,
                            outputTransformation = if (scene == null) null else rememberReadingSelection(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                color = MaterialTheme.colorScheme.onSurface, fontFamily = FontFamily.Monospace,
                            ),
                            modifier = Modifier.fillMaxWidth().workspaceQuote(text, onQuote),
                        )
                    }
                } else SelectionContainer {
                    Text(
                        remember(part, highlight, hit, selectedStyle) {
                            val marked = AnnotatedString(part).withFindHighlight(highlight)
                            if (hit != null && hit < start + part.length && hit + query.length > start) {
                                AnnotatedString.Builder(marked).apply {
                                    addStyle(selectedStyle, (hit - start).coerceAtLeast(0), (hit + query.length - start).coerceAtMost(part.length))
                                }.toAnnotatedString()
                            } else marked
                        },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        onTextLayout = { layout = it },
                    )
                }
            }
        }
    }
    if (scene == null) renderBody() else ReadingSurface(scene, Modifier.fillMaxWidth().fillMaxHeight(), content = renderBody)
}

private const val TEXT_CHARS = 4096

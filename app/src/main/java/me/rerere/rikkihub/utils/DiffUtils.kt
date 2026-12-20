package me.rerere.rikkihub.utils

import com.github.difflib.DiffUtils
import com.github.difflib.UnifiedDiffUtils

private const val DEFAULT_CONTEXT_LINES = 3

/** Keep large edits visible without storing multi-megabyte lines in the chat history. */
internal fun workspaceEditDiff(before: String, after: String, path: String): String? {
    if (maxOf(before.length, after.length) <= 256 * 1024) return generateUnifiedDiff(before, after, path)
    val shorter = minOf(before.length, after.length)
    var prefix = 0
    while (prefix < shorter && before[prefix] == after[prefix]) prefix++
    if (prefix == before.length && prefix == after.length) return null
    var suffix = 0
    while (suffix < shorter - prefix && before[before.lastIndex - suffix] == after[after.lastIndex - suffix]) suffix++

    val context = 4096
    var start = (prefix - context).coerceAtLeast(0)
    if (start > 0 && before[start].isLowSurrogate()) start--
    var skippedLines = 0
    for (i in 0 until start) {
        if (before[i] == '\n' || before[i] == '\r' && before[i + 1] != '\n') skippedLines++
    }
    val skipEnd = (suffix - context).coerceAtLeast(0)
    fun excerpt(text: String): String = buildString {
        var end = minOf(text.length.toLong() - skipEnd, prefix.toLong() + context * 2).toInt()
        if (end < text.length && text[end].isLowSurrogate()) end++
        if (start > 0) append('…')
        append(text, start, end)
        if (end < text.length) append('…')
    }

    val diff = generateUnifiedDiff(excerpt(before), excerpt(after), path) ?: return null
    if (skippedLines == 0) return diff
    return Regex("""(?m)^@@ -(\d+),(\d+) \+(\d+),(\d+) @@""").replace(diff) {
        val (oldStart, oldCount, newStart, newCount) = it.destructured
        "@@ -${oldStart.toInt() + skippedLines},$oldCount +${newStart.toInt() + skippedLines},$newCount @@"
    }
}

/**
 * 生成 [oldText] 到 [newText] 的 unified diff 文本, 内容相同时返回 null
 */
fun generateUnifiedDiff(
    oldText: String,
    newText: String,
    path: String,
    contextLines: Int = DEFAULT_CONTEXT_LINES,
): String? {
    if (oldText == newText) return null
    val oldLines = oldText.lines()
    val newLines = newText.lines()
    val patch = DiffUtils.diff(oldLines, newLines)
    if (patch.deltas.isEmpty()) return null
    return UnifiedDiffUtils
        .generateUnifiedDiff("a/$path", "b/$path", oldLines, patch, contextLines)
        .joinToString("\n")
}

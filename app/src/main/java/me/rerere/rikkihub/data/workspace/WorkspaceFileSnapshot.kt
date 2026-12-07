package me.rerere.rikkihub.data.workspace

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkihub.data.ai.transformers.TransformerContext
import me.rerere.rikkihub.utils.fileSizeToString
import me.rerere.workspace.WorkspaceFileEntry

/**
 * 工作区开关「首条消息附带文件列表」：会话第一条用户消息发送时，把工作目录（选了 cwd 就是 cwd，否则
 * `/workspace`）的列表（默认一层，相当于 `ls`；可设多层，见 [formatWorkspaceFileTree]）冻结进该消息第一个 part 的 metadata，省掉模型开场先 ls 一次。
 * 只在发送时拍一次，之后每次请求原样附带，不随文件变化重拍（否则会打断 prompt cache）。
 */
const val WORKSPACE_FILE_SNAPSHOT_METADATA_KEY = "workspaceFileSnapshot"

/** 列表最多列出的条目数，超出部分只给数量。 */
const val WORKSPACE_FILE_SNAPSHOT_MAX_ENTRIES = 200

val UIMessagePart.workspaceFileSnapshot: String?
    get() = metadata?.get(WORKSPACE_FILE_SNAPSHOT_METADATA_KEY)?.jsonPrimitive?.contentOrNull

/**
 * XML 1.0 illegal code point filter (`< U+0020` except `\t`/`\n`/`\r`, `U+FFFE`, `U+FFFF`, unpaired surrogates)
 * plus snapshot control-char sanitization (`U+007F`, and `\r`/`\n` when [replaceNewlines] is true) -> `U+FFFD`.
 */
private inline fun sanitizeXmlChars(
    value: String,
    replaceNewlines: Boolean,
    emit: (codePoint: Int) -> Unit,
) {
    var i = 0
    val len = value.length
    while (i < len) {
        val ch = value[i]
        val cp: Int
        if (Character.isHighSurrogate(ch)) {
            if (i + 1 < len && Character.isLowSurrogate(value[i + 1])) {
                cp = Character.toCodePoint(ch, value[i + 1])
                i += 2
            } else {
                cp = 0xFFFD
                i += 1
            }
        } else if (Character.isLowSurrogate(ch)) {
            cp = 0xFFFD
            i += 1
        } else {
            cp = ch.code
            i += 1
        }
        val illegalXml10 = (cp < 0x20 && cp != 0x09 && cp != 0x0A && cp != 0x0D) ||
            cp == 0xFFFE || cp == 0xFFFF
        val sanitizedControl = cp == 0x7F || (replaceNewlines && (cp == 0x0A || cp == 0x0D))
        emit(if (illegalXml10 || sanitizedControl) 0xFFFD else cp)
    }
}

internal fun escapeXmlAttr(value: String): String = buildString(value.length) {
    sanitizeXmlChars(value, replaceNewlines = false) { cp ->
        when (cp) {
            '&'.code -> append("&amp;")
            '"'.code -> append("&quot;")
            '<'.code -> append("&lt;")
            '>'.code -> append("&gt;")
            '\r'.code -> append("&#xD;")
            '\n'.code -> append("&#xA;")
            '\t'.code -> append("&#x9;")
            else -> appendCodePoint(cp)
        }
    }
}

internal fun escapeXmlText(value: String, replaceNewlines: Boolean = false): String = buildString(value.length) {
    sanitizeXmlChars(value, replaceNewlines = replaceNewlines) { cp ->
        when (cp) {
            '&'.code -> append("&amp;")
            '<'.code -> append("&lt;")
            '>'.code -> append("&gt;")
            else -> appendCodePoint(cp)
        }
    }
}

/** `ls` 式的一层列表：目录在名字后加 `/`，文件带大小；顺序沿用文件列表（目录在前，按名字）。 */
fun formatWorkspaceFileSnapshot(
    guestPath: String,
    entries: List<WorkspaceFileEntry>,
    maxEntries: Int = WORKSPACE_FILE_SNAPSHOT_MAX_ENTRIES,
    isRemote: Boolean = false,
    remoteDisplayPath: String? = null,
): String = buildString {
    if (!isRemote) {
        append("<workspace_files path=\"").append(guestPath).append("\">\n")
        append("Listing of ").append(guestPath)
            .append(" taken when this conversation started (like `ls`; it is not refreshed):\n")
        if (entries.isEmpty()) append("(empty)\n")
        entries.take(maxEntries).forEach { entry ->
            if (entry.isDirectory) append(entry.name).append("/\n")
            else append(entry.name).append("  ").append(entry.sizeBytes.fileSizeToString()).append('\n')
        }
        if (entries.size > maxEntries) append("… and ").append(entries.size - maxEntries).append(" more\n")
        append("</workspace_files>")
    } else {
        append("<workspace_files path=\"").append(escapeXmlAttr(guestPath)).append("\"")
        if (remoteDisplayPath != null) {
            append(" remote_path=\"").append(escapeXmlAttr(remoteDisplayPath)).append("\"")
        }
        append(">\n")
        append("Listing of ").append(escapeXmlText(guestPath))
        if (remoteDisplayPath != null) {
            append(" (remote directory ").append(escapeXmlText(remoteDisplayPath)).append(")")
        }
        append(" taken when this conversation started (like `ls`; it is not refreshed):\n")
        if (entries.isEmpty()) append("(empty)\n")
        entries.take(maxEntries).forEach { entry ->
            val safeName = escapeXmlText(entry.name, replaceNewlines = true)
            if (entry.isDirectory) append(safeName).append("/\n")
            else append(safeName).append("  ").append(entry.sizeBytes.fileSizeToString()).append('\n')
        }
        if (entries.size > maxEntries) append("… and ").append(entries.size - maxEntries).append(" more\n")
        append("</workspace_files>")
    }
}

/** 可设置的最大层数（App/Web 设置都按这个范围收）。 */
const val WORKSPACE_FILE_SNAPSHOT_MAX_DEPTH = 10

/** 只列名字、不往下展开的目录：内容多且对模型基本是噪音。 */
private val WORKSPACE_FILE_SNAPSHOT_NOT_EXPANDED = setOf(".git", "node_modules")

/**
 * 多层列表（`depth` ≥ 2）：缩进树形，目录在名字后加 `/`。条目先按层广度优先选入（总数仍受
 * [maxEntries] 限制），保证上层完整，深层多了就截断并写「… and N more」。[listChildren] 读不了
 * 返回 null，该目录只列名字。`depth` ≤ 1 时与 [formatWorkspaceFileSnapshot] 逐字相同。
 */
fun formatWorkspaceFileTree(
    guestPath: String,
    depth: Int,
    rootEntries: List<WorkspaceFileEntry>,
    maxEntries: Int = WORKSPACE_FILE_SNAPSHOT_MAX_ENTRIES,
    isRemote: Boolean = false,
    remoteDisplayPath: String? = null,
    listChildren: (WorkspaceFileEntry) -> List<WorkspaceFileEntry>?,
): String {
    val levels = depth.coerceIn(1, WORKSPACE_FILE_SNAPSHOT_MAX_DEPTH)
    if (levels == 1) {
        return formatWorkspaceFileSnapshot(guestPath, rootEntries, maxEntries, isRemote, remoteDisplayPath)
    }

    class Node(val entry: WorkspaceFileEntry, val level: Int) {
        var listed: List<WorkspaceFileEntry>? = null
        val included = ArrayList<Node>()
        val notExpanded get() = entry.isDirectory && entry.name in WORKSPACE_FILE_SNAPSHOT_NOT_EXPANDED
    }

    var budget = maxEntries
    val roots = rootEntries.take(budget).map { Node(it, 1) }
    budget -= roots.size
    val queue = ArrayDeque(roots)
    while (queue.isNotEmpty()) {
        val node = queue.removeFirst()
        if (!node.entry.isDirectory || node.notExpanded || node.level >= levels) continue
        val children = listChildren(node.entry) ?: continue
        node.listed = children
        children.take(budget).forEach { child ->
            val childNode = Node(child, node.level + 1)
            node.included += childNode
            queue.addLast(childNode)
        }
        budget -= node.included.size
    }

    return renderWorkspaceFileTree(
        guestPath = guestPath,
        levels = levels,
        rootEntries = rootEntries,
        rootsCount = roots.size,
        isRemote = isRemote,
        remoteDisplayPath = remoteDisplayPath,
    ) { emitLine ->
        fun emit(node: Node) {
            val indent = "  ".repeat(node.level - 1)
            val displayName = if (isRemote) escapeXmlText(node.entry.name, replaceNewlines = true) else node.entry.name
            emitLine(indent, displayName, node.notExpanded, node.entry.isDirectory, node.entry.sizeBytes)
            node.included.forEach(::emit)
            val hidden = (node.listed?.size ?: 0) - node.included.size
            if (hidden > 0) emitLine("$indent  … and $hidden more", "", false, false, -1L)
        }
        roots.forEach(::emit)
    }
}

/** Suspending counterpart that checks coroutine cancellation before expanding each directory level. */
internal suspend fun formatWorkspaceFileTreeSuspending(
    guestPath: String,
    depth: Int,
    rootEntries: List<WorkspaceFileEntry>,
    maxEntries: Int = WORKSPACE_FILE_SNAPSHOT_MAX_ENTRIES,
    isRemote: Boolean = false,
    remoteDisplayPath: String? = null,
    listChildren: suspend (WorkspaceFileEntry) -> List<WorkspaceFileEntry>?,
): String {
    val levels = depth.coerceIn(1, WORKSPACE_FILE_SNAPSHOT_MAX_DEPTH)
    if (levels == 1) {
        return formatWorkspaceFileSnapshot(guestPath, rootEntries, maxEntries, isRemote, remoteDisplayPath)
    }

    class Node(val entry: WorkspaceFileEntry, val level: Int) {
        var listed: List<WorkspaceFileEntry>? = null
        val included = ArrayList<Node>()
        val notExpanded get() = entry.isDirectory && entry.name in WORKSPACE_FILE_SNAPSHOT_NOT_EXPANDED
    }

    var budget = maxEntries
    val roots = rootEntries.take(budget).map { Node(it, 1) }
    budget -= roots.size
    val queue = ArrayDeque(roots)
    while (queue.isNotEmpty()) {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val node = queue.removeFirst()
        if (!node.entry.isDirectory || node.notExpanded || node.level >= levels) continue
        val children = listChildren(node.entry) ?: continue
        node.listed = children
        children.take(budget).forEach { child ->
            val childNode = Node(child, node.level + 1)
            node.included += childNode
            queue.addLast(childNode)
        }
        budget -= node.included.size
    }

    return renderWorkspaceFileTree(
        guestPath = guestPath,
        levels = levels,
        rootEntries = rootEntries,
        rootsCount = roots.size,
        isRemote = isRemote,
        remoteDisplayPath = remoteDisplayPath,
    ) { emitLine ->
        fun emit(node: Node) {
            val indent = "  ".repeat(node.level - 1)
            val displayName = if (isRemote) escapeXmlText(node.entry.name, replaceNewlines = true) else node.entry.name
            emitLine(indent, displayName, node.notExpanded, node.entry.isDirectory, node.entry.sizeBytes)
            node.included.forEach(::emit)
            val hidden = (node.listed?.size ?: 0) - node.included.size
            if (hidden > 0) emitLine("$indent  … and $hidden more", "", false, false, -1L)
        }
        roots.forEach(::emit)
    }
}

private inline fun renderWorkspaceFileTree(
    guestPath: String,
    levels: Int,
    rootEntries: List<WorkspaceFileEntry>,
    rootsCount: Int,
    isRemote: Boolean,
    remoteDisplayPath: String?,
    emitNodes: (emitLine: (indentOrRaw: String, displayName: String, notExpanded: Boolean, isDirectory: Boolean, sizeBytes: Long) -> Unit) -> Unit,
): String = buildString {
    if (!isRemote) {
        append("<workspace_files path=\"").append(guestPath).append("\" depth=\"").append(levels).append("\">\n")
        append("Listing of ").append(guestPath).append(", ").append(levels)
            .append(" levels deep, taken when this conversation started (like `ls -R`; it is not refreshed):\n")
    } else {
        append("<workspace_files path=\"").append(escapeXmlAttr(guestPath)).append("\"")
        if (remoteDisplayPath != null) {
            append(" remote_path=\"").append(escapeXmlAttr(remoteDisplayPath)).append("\"")
        }
        append(" depth=\"").append(levels).append("\">\n")
        append("Listing of ").append(escapeXmlText(guestPath))
        if (remoteDisplayPath != null) {
            append(" (remote directory ").append(escapeXmlText(remoteDisplayPath)).append(")")
        }
        append(", ").append(levels)
            .append(" levels deep, taken when this conversation started (like `ls -R`; it is not refreshed):\n")
    }
    if (rootEntries.isEmpty()) append("(empty)\n")
    emitNodes { indentOrRaw, displayName, notExpanded, isDirectory, sizeBytes ->
        if (sizeBytes < 0L) {
            append(indentOrRaw).append('\n')
        } else {
            append(indentOrRaw).append(displayName)
            when {
                notExpanded -> append("/  (not expanded)")
                isDirectory -> append('/')
                else -> append("  ").append(sizeBytes.fileSizeToString())
            }
            append('\n')
        }
    }
    if (rootEntries.size > rootsCount) append("… and ").append(rootEntries.size - rootsCount).append(" more\n")
    append("</workspace_files>")
}

/** 把快照记到第一个能带 metadata 的 part 上（文字、图片、文档）；没有这类 part 时原样返回。 */
fun List<UIMessagePart>.withWorkspaceFileSnapshot(snapshot: String): List<UIMessagePart> {
    val index = indexOfFirst { it is UIMessagePart.Text || it is UIMessagePart.Image || it is UIMessagePart.Document }
    if (index < 0) return this
    val part = this[index]
    val metadata = buildJsonObject {
        part.metadata?.forEach { (key, value) -> put(key, value) }
        put(WORKSPACE_FILE_SNAPSHOT_METADATA_KEY, JsonPrimitive(snapshot))
    }
    val tagged = when (part) {
        is UIMessagePart.Text -> part.copy(metadata = metadata)
        is UIMessagePart.Image -> part.copy(metadata = metadata)
        is UIMessagePart.Document -> part.copy(metadata = metadata)
        else -> part
    }
    return toMutableList().apply { this[index] = tagged }
}

/** 请求时把冻结的快照作为一段文字接在该用户消息末尾（只给模型看，界面不显示）。 */
object WorkspaceFileSnapshotTransformer : InputMessageTransformer {
    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> =
        messages.map { message ->
            if (message.role != MessageRole.USER) return@map message
            val snapshot = message.parts.firstNotNullOfOrNull { it.workspaceFileSnapshot } ?: return@map message
            // 前置空行：有的 provider 把同一消息的文字段直接首尾相接
            message.copy(parts = message.parts + UIMessagePart.Text("\n\n" + snapshot))
        }
}

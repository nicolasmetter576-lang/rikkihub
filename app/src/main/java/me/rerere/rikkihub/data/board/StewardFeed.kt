package me.rerere.rikkihub.data.board

import me.rerere.rikkihub.data.projects.isProjectPart
import me.rerere.rikkihub.data.projects.withoutOldProjectCalls

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.displayTextOf
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.service.isCancelledUnsent
import me.rerere.rikkihub.utils.JsonInstant
import java.security.MessageDigest

/**
 * What the board steward is told of the main chat: each message rendered once into a fixed text
 * that both the feed and the message's fingerprint come from, so only a change the steward would see counts as a
 * rewrite. Pure logic; the steward keeps the [FedMessage] path of its last feed.
 */
object StewardFeed {
    /** Most UTF-8 bytes of one feed chunk (one FEED row, one `session/prompt` of an `agy` steward). */
    const val CHUNK_BYTES = 150 * 1024
    const val FIRST_FEED_MESSAGES = 20

    @Serializable
    data class FedMessage(val id: String, val hash: String)

    /** The board switches the steward is told about when they change. */
    @Serializable
    data class Flags(
        val locked: Boolean = false,
        val mainAware: Boolean = true,
        val mode: CollaborationMode = CollaborationMode.TRINE,
        val specialistId: String? = null,
        val specialistName: String? = null,
        val turnTarget: String? = null,
    )

    /** A feed: its chunks (empty when nothing the steward would see changed) and the path to remember. */
    class Feed(val chunks: List<String>, val fedPath: List<FedMessage>, val sources: List<Set<String>>)

    /**
     * The feed that brings the steward from [fedPath] (null before the first feed) to [messages], the conversation's current
     * path without a reply still being generated. [notices] (board changes) come first. On the first feed only the
     * part after the last compression point is sent, at most [FIRST_FEED_MESSAGES] messages, fewer while the text does
     * not pass [firstFeedFits] (never fewer than one).
     */
    fun feed(
        messages: List<UIMessage>,
        fedPath: List<FedMessage>?,
        notices: List<String> = emptyList(),
        firstFeedFits: (String) -> Boolean = { true },
    ): Feed {
        val path = messages.withoutCancelled()
        val bodies = renderPath(path)
        val digest = MessageDigest.getInstance("SHA-256")
        val nowPath = path.mapIndexed { index, message -> FedMessage(message.id.toString(), digest.fingerprint(message, bodies[index])) }
        val sources = mutableListOf<String>()
        fun pieces(from: Int): List<String> {
            sources.clear()
            return (from until path.size).mapNotNull { index ->
                piece(path[index], index, bodies[index])?.also { sources += nowPath[index].id }
            }
        }
        val lastCheckpoint = path.indexOfLast { it.isContextCheckpoint }

        val texts = if (fedPath == null) {
            var from = maxOf(lastCheckpoint, 0, path.size - FIRST_FEED_MESSAGES)
            while (from < path.size - 1 && !firstFeedFits(pieces(from).joinToString(SEPARATOR))) from++
            listOfNotNull("此前还有 $from 条消息未提供。".takeIf { from > 0 }) + pieces(from)
        } else {
            var same = 0
            while (same < nowPath.size && same < fedPath.size && nowPath[same] == fedPath[same]) same++
            when {
                same == fedPath.size -> pieces(same)
                same == path.size -> listOf("主会话删除了第 ${same + 1} 条起的消息，现在共 $same 条。")
                else -> {
                    // A rewrite before the last compression point is fed from that point: the main model sees no further back.
                    val from = maxOf(same, lastCheckpoint)
                    val fedIds = fedPath.mapTo(HashSet()) { it.id }
                    val newCheckpoint = path[from].isContextCheckpoint && path[from].id.toString() !in fedIds
                    val note = when {
                        newCheckpoint && path[from].isClearContextCheckpoint ->
                            "主会话在第 ${from + 1} 条清空了上下文，主会话的模型看不到之前的内容。此后的消息如下："
                        newCheckpoint -> "主会话压缩了更早的内容：第 ${from + 1} 条是摘要，主会话的模型只看得到摘要和其后的消息。从这里起："
                        from > same -> "主会话自第 ${same + 1} 条起有改动，在最近的压缩点之前，主会话的模型只看得到压缩点起的内容。从第 ${from + 1} 条起现在是："
                        else -> "主会话自第 ${same + 1} 条起改为："
                    }
                    listOf(note) + pieces(from)
                }
            }
        }
        val all = notices + texts
        val byChunk = mutableListOf<MutableSet<String>>()
        val offset = all.size - sources.size
        val chunks = chunk(all) { pieceIndex, chunkIndex ->
            if (byChunk.size == chunkIndex) byChunk.add(linkedSetOf())
            if (pieceIndex >= offset) byChunk[chunkIndex].add(sources[pieceIndex - offset])
        }
        return Feed(chunks, nowPath, byChunk)
    }

    /** The board's switches, told at the start of a steward's history (its first feed). */
    fun statusLine(boardName: String, flags: Flags): String =
        "当前看板「$boardName」：${if (flags.locked) "已锁定" else "未锁定"}；「主会话知道看板」${if (flags.mainAware) "已打开" else "已关闭"}。"

    /**
     * What the steward is told about the board between feeds: a switched board, the user's own edits (the snapshot at
     * the last feed against now, both as [revealHidden] shows them) and switched [Flags]. Nothing before the first feed.
     */
    fun boardNotices(
        fedBoardId: String?,
        fedSnapshot: BoardSnapshot?,
        fedFlags: Flags?,
        boardId: String?,
        boardName: String,
        snapshot: BoardSnapshot?,
        flags: Flags,
        revealHidden: Boolean,
    ): List<String> {
        if (fedFlags == null) return emptyList()
        val notices = mutableListOf<String>()
        if (boardId != fedBoardId) {
            notices += when {
                boardId == null -> "这个会话现在没有看板了。"
                fedBoardId == null -> "这个会话有了看板「$boardName」。"
                else -> "看板换成了「$boardName」。"
            }
        } else if (fedSnapshot != null && snapshot != null) {
            boardEdits(fedSnapshot, snapshot, revealHidden)?.let { notices += it }
        }
        if (boardId != null) {
            if (flags.locked != fedFlags.locked) {
                notices += if (flags.locked) "用户锁定了看板：解锁之前，维护会话的改动不会提交。" else "用户解锁了看板。"
            }
            if (flags.mainAware != fedFlags.mainAware) {
                notices += if (flags.mainAware) {
                    "用户打开了「主会话知道看板」：主会话可以向你提出看板请求，你写给主会话的信会送到。"
                } else {
                    "用户关闭了「主会话知道看板」：主会话不再知道看板，你写的信不会送达。"
                }
            }
        }
        return notices
    }

    private fun boardEdits(before: BoardSnapshot, after: BoardSnapshot, revealHidden: Boolean): String? {
        val changes = mutableListOf<String>()
        val beforePanels = before.panels.associateBy { it.id }
        val afterPanels = after.panels.associateBy { it.id }
        after.panels.filter { it.id !in beforePanels }.forEach { changes += "新增面板「${it.title}」" }
        before.panels.filter { it.id !in afterPanels }.forEach { changes += "删除面板「${it.title}」" }
        after.panels.filter { it.id in beforePanels && beforePanels[it.id] != it }.forEach { changes += "改了面板「${it.title}」" }
        val beforeState = BoardStateFilter.filterForViewer(before.state, revealHidden).state
        val afterState = BoardStateFilter.filterForViewer(after.state, revealHidden).state
        if (beforeState.without(ENTITY_KEYS) != afterState.without(ENTITY_KEYS)) changes += "改了状态"
        if (beforeState["_entities"] != afterState["_entities"]) changes += "改了实体档案"
        if (beforeState["_relations"] != afterState["_relations"]) changes += "改了关系"
        if (before.theme != after.theme) changes += "改了主题"
        return changes.takeIf { it.isNotEmpty() }?.joinToString("；", prefix = "用户手动改了看板：", postfix = "。")
    }

    /**
     * Fingerprinted path for [messages], matching what [feed] stores in `board_steward.fed_path`.
     */
    fun fedPathOf(messages: List<UIMessage>): List<FedMessage> {
        val path = messages.withoutCancelled()
        val digest = MessageDigest.getInstance("SHA-256")
        val rendered = renderPath(path)
        return path.mapIndexed { index, message ->
            FedMessage(message.id.toString(), digest.fingerprint(message, rendered[index]))
        }
    }

    /**
     * Whether [fedPath] already covers [messages] with identical message ids and rendered fingerprints.
     * Edits or branch rewrites that keep the last message id change the fingerprint and return false.
     */
    fun isPathFed(fedPath: List<FedMessage>?, messages: List<UIMessage>): Boolean {
        val path = messages.withoutCancelled()
        if (fedPath == null || path.isEmpty() || fedPath.size < path.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        val rendered = renderPath(path)
        return path.indices.all { index ->
            val message = path[index]
            val fed = fedPath[index]
            fed.id == message.id.toString() && fed.hash == digest.fingerprint(message, rendered[index])
        }
    }

    /** A question whose send was cancelled never reached the main model, so the steward does not see it either. */
    private fun List<UIMessage>.withoutCancelled() = filterNot { it.isCancelledUnsent }

    /** Whether the last message of [path] carries any content visible to the steward (respecting synthetic & `!command` filters). */
    fun hasVisibleTail(path: List<UIMessage>): Boolean = path.lastOrNull()?.let { render(it, null).isNotEmpty() } == true

    /**
     * Each message of [path] as the steward reads it; empty for what it never sees. `!command` exchanges stay out as
     * in [me.rerere.rikkihub.data.cli.CliPrompts.transcript]: they never reached the main model.
     */
    internal fun renderPath(path: List<UIMessage>): List<String> =
        path.withoutOldProjectCalls().mapIndexed { index, message -> render(message, path.getOrNull(index + 1)) }

    @Suppress("DEPRECATION")
    private fun render(message: UIMessage, next: UIMessage?): String {
        fun isLocalCommand(item: UIMessage?) =
            item != null && item.parts.isNotEmpty() && item.parts.all(AcpParts::isLocalCommand)
        if (message.isSynthetic || message.isNoticeOnly() || isLocalCommand(message) || isLocalCommand(next)) return ""
        val lines = message.parts.mapNotNullTo(ArrayList(message.parts.size)) { part ->
            if (part.isProjectPart()) return@mapNotNullTo null
            when (part) {
                is UIMessagePart.Text -> message.displayTextOf(part).takeIf { it.isNotBlank() }
                is UIMessagePart.Tool -> renderTool(part)
                is UIMessagePart.ToolCall -> "[工具 ${part.toolName}] 参数：${part.arguments}"
                is UIMessagePart.ToolResult -> "[结果 ${part.toolName}] ${json(part.content)}"
                is UIMessagePart.ServerTool -> buildString {
                    append("[服务端工具 ${part.toolName}]")
                    part.input?.let { append(" 参数：${json(it)}") }
                    part.output?.let { append("\n[结果] ${json(it)}") }
                }
                is UIMessagePart.Image -> "[图片：${part.url.substringAfterLast('/')}]"
                is UIMessagePart.Video -> "[视频：${part.url.substringAfterLast('/')}]"
                is UIMessagePart.Audio -> "[音频：${part.url.substringAfterLast('/')}]"
                is UIMessagePart.Document -> "[文件：${part.fileName}]"
                is UIMessagePart.Reasoning, UIMessagePart.Search, is UIMessagePart.Notice -> null
            }
        }
        if (message.role == MessageRole.USER) BoardDiceBridge.turnSummary(message)?.let(lines::add)
        return lines.singleOrNull() ?: lines.joinToString("\n")
    }

    private fun renderTool(part: UIMessagePart.Tool): String = buildString {
        val acp = part.metadata?.containsKey(AcpParts.META_KEY) == true
        append("[工具 ${if (acp) AcpParts.titleOf(part) else part.toolName}]")
        if (part.input.isNotBlank()) append(" 参数：${part.input}")
        if (acp) {
            AcpParts.status(part)?.takeIf { it != "completed" }?.let { append("（$it）") }
            AcpParts.unifiedDiffOf(part)?.let { append("\n$it") }
        }
        val output = part.output.joinToString("\n") { output ->
            when (output) {
                is UIMessagePart.Text -> output.text
                is UIMessagePart.Image -> "[图片：${output.url.substringAfterLast('/')}]"
                is UIMessagePart.Document -> "[文件：${output.fileName}]"
                else -> ""
            }
        }.trim()
        val approval = part.approvalState
        when {
            output.isNotEmpty() -> append("\n[结果] $output")
            approval is ToolApprovalState.Denied -> append("\n[结果] 用户拒绝了这次调用")
            approval is ToolApprovalState.Answered -> append("\n[结果] 用户回答：${approval.answer}")
        }
    }

    private fun piece(message: UIMessage, index: Int, body: String): String? = when {
        message.isClearContextCheckpoint -> "[第 ${index + 1} 条 · 清空上下文]"
        body.isEmpty() -> null
        else -> {
            val who = when {
                message.isContextCheckpoint -> "压缩摘要"
                message.role == MessageRole.USER -> "用户"
                message.role == MessageRole.ASSISTANT -> "助手"
                else -> message.role.name.lowercase()
            }
            "[第 ${index + 1} 条 · $who]\n$body"
        }
    }

    private fun MessageDigest.fingerprint(message: UIMessage, body: String): String {
        val kind = if (message.isContextCheckpoint) "CHECKPOINT" else message.role.name
        update(kind.toByteArray())
        update('\n'.code.toByte())
        return digest(body.toByteArray()).toHexString(0, 8)
    }

    /**
     * Packs [pieces] in order into chunks of at most [limit] UTF-8 bytes, a piece never split while it fits in one
     * chunk. A longer piece is split at line ends (at characters within an overlong line); its later parts start with
     * "（续）".
     */
    internal fun chunk(
        pieces: List<String>,
        limit: Int = CHUNK_BYTES,
        onPiece: ((piece: Int, chunk: Int) -> Unit)? = null,
    ): List<String> {
        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        var currentBytes = 0
        fun add(text: String, pieceIndex: Int) {
            val bytes = utf8Length(text)
            if (current.isNotEmpty() && currentBytes + SEPARATOR_BYTES + bytes > limit) {
                chunks += current.toString()
                current.clear()
                currentBytes = 0
            }
            if (current.isNotEmpty()) {
                current.append(SEPARATOR)
                currentBytes += SEPARATOR_BYTES
            }
            current.append(text)
            currentBytes += bytes
            onPiece?.invoke(pieceIndex, chunks.size)
        }
        pieces.forEachIndexed { pieceIndex, piece ->
            if (utf8Length(piece) <= limit) add(piece, pieceIndex) else split(piece, limit - CONTINUED_BYTES).forEachIndexed { index, part ->
                add(if (index == 0) part else CONTINUED + part, pieceIndex)
            }
        }
        if (current.isNotEmpty()) chunks += current.toString()
        return chunks
    }

    /** [text] cut into parts of at most [limit] bytes, at line ends where a line fits. */
    private fun split(text: String, limit: Int): List<String> {
        val parts = mutableListOf<String>()
        val part = StringBuilder()
        var partBytes = 0
        fun flush() {
            if (part.isNotEmpty()) parts += part.toString().removeSuffix("\n")
            part.clear()
            partBytes = 0
        }
        text.split('\n').forEach { line ->
            val lineBytes = utf8Length(line) + 1
            if (partBytes + lineBytes > limit) flush()
            if (lineBytes <= limit) {
                part.append(line).append('\n')
                partBytes += lineBytes
            } else {
                var start = 0
                while (start < line.length) {
                    var end = start
                    var bytes = 0
                    while (end < line.length) {
                        val codePoint = line.codePointAt(end)
                        val size = when {
                            codePoint < 0x80 -> 1
                            codePoint < 0x800 -> 2
                            codePoint < 0x10000 -> 3
                            else -> 4
                        }
                        if (bytes + size > limit) break
                        bytes += size
                        end += Character.charCount(codePoint)
                    }
                    parts += line.substring(start, end)
                    start = end
                }
            }
        }
        flush()
        return parts
    }

    private fun utf8Length(text: String) = text.toByteArray(Charsets.UTF_8).size

    private fun json(element: JsonElement) = JsonInstant.encodeToString(JsonElement.serializer(), element)

    private fun JsonObject.without(keys: Set<String>) = JsonObject(filterKeys { it !in keys })

    private val ENTITY_KEYS = setOf("_entities", "_relations")
    private const val SEPARATOR = "\n\n"
    private const val SEPARATOR_BYTES = 2
    private const val CONTINUED = "（续）\n"
    private val CONTINUED_BYTES = CONTINUED.toByteArray(Charsets.UTF_8).size
}

package me.rerere.rikkihub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.board.CompanionRevision
import me.rerere.rikkihub.data.ai.transformers.withoutMessageRecord
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Entry
import me.rerere.rikkihub.data.cli.CliInput
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import kotlin.uuid.Uuid
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkihub.data.workspace.WORKSPACE_PATH_METADATA_KEY
import me.rerere.rikkihub.data.workspace.workspacePath

internal class MissingAgyFile(val index: Int, val name: String, val mime: String) : IllegalStateException(name)

internal val UIMessagePart.agyFileUrl get() = when (this) {
    is UIMessagePart.Image -> url
    is UIMessagePart.Document -> url
    is UIMessagePart.Audio -> url
    is UIMessagePart.Video -> url
    else -> null
}

internal val UIMessagePart.agyFileDigest get() = (metadata?.get("rk_agy_content") as? JsonPrimitive)?.content

internal fun File.attachmentDigest(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().buffered().use { stream ->
        val bytes = ByteArray(65536)
        while (true) {
            val size = stream.read(bytes)
            if (size < 0) break
            digest.update(bytes, 0, size)
        }
    }
    return digest.digest().toHexString()
}

internal fun UIMessagePart.identifiedFile(digest: String?, replacement: String? = null): UIMessagePart {
    val info = metadata.orEmpty().toMutableMap()
    if (replacement != null) {
        info.remove(WORKSPACE_PATH_METADATA_KEY)
        info.remove("fileId")
    }
    if (digest == null) info.remove("rk_agy_content") else info["rk_agy_content"] = JsonPrimitive(digest)
    val data = info.takeIf { it.isNotEmpty() }?.let(::JsonObject)
    return when (this) {
        is UIMessagePart.Image -> copy(url = replacement ?: url, metadata = data)
        is UIMessagePart.Document -> copy(url = replacement ?: url, metadata = data)
        is UIMessagePart.Audio -> copy(url = replacement ?: url, metadata = data)
        is UIMessagePart.Video -> copy(url = replacement ?: url, metadata = data)
        else -> this
    }
}

private fun UIMessagePart.sameAgyPart(other: UIMessagePart): Boolean {
    if (this == other) return true
    if (agyFileDigest == null || agyFileDigest != other.agyFileDigest || workspacePath != other.workspacePath) return false
    return when {
        this is UIMessagePart.Image && other is UIMessagePart.Image -> originalDetail == other.originalDetail
        this is UIMessagePart.Document && other is UIMessagePart.Document -> fileName == other.fileName && mime == other.mime
        this is UIMessagePart.Audio && other is UIMessagePart.Audio -> true
        this is UIMessagePart.Video && other is UIMessagePart.Video -> true
        else -> false
    }
}

internal fun List<UIMessagePart>.sameAgyParts(other: List<UIMessagePart>): Boolean =
    size == other.size && indices.all { this[it].sameAgyPart(other[it]) }

internal fun ConversationCliSession.awaitingHistory(message: UIMessage): Boolean =
    message.cliHistoryStatus == "unsent" && message.id.toString() !in agyCarried && message.id.toString() !in agyPartlyCarried

internal fun Conversation.withoutPendingHistory(): Conversation {
    val cli = cliSession ?: return this
    val kept = messageNodes.filterNot { cli.awaitingHistory(it.currentMessage) }
    return if (kept.size == messageNodes.size) this else copy(messageNodes = kept)
}

internal fun Conversation.isAgyLocalCommand(messageId: Uuid): Boolean {
    val index = messageNodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }
    if (index < 0) return false
    return AcpParts.isLocalRecord(messageNodes[index].currentMessage, messageNodes.getOrNull(index + 1)?.currentMessage)
}

internal fun Conversation.markShellBeforeRemoval(index: Int): Conversation {
    val message = messageNodes[index].currentMessage
    if (!isAgyLocalCommand(message.id)) return this
    val peer = if (message.role == MessageRole.USER) index + 1 else index - 1
    val other = messageNodes.getOrNull(peer)?.currentMessage ?: return this
    val command = if (message.role == MessageRole.USER) message else other
    val output = if (message.role == MessageRole.USER) other else message
    if (!AcpParts.isLocalRecord(command, output) || AcpParts.isLocalRecord(command)) return this
    val pair = output.getTools().singleOrNull()?.toolCallId ?: return this
    return copy(messageNodes = messageNodes.mapIndexed { position, node ->
        if (position != peer && position != index) node else node.copy(messages = node.messages.map {
            if (it.id == node.currentMessage.id) AcpParts.run { it.tagLocalCommand(pair) } else it
        })
    })
}

internal fun Conversation.excludedAgyQuestion(message: UIMessage): Set<String> {
    if (cliSession?.agentId != me.rerere.rikkihub.data.cli.CliAgent.AGY) return emptySet()
    val question = agyQuestion(message) ?: return emptySet()
    val excluded = ContextJournal.policy(id).excluded
    return getMessageNodeByMessageId(question.id)?.messages.orEmpty().map { it.id.toString() }.intersect(excluded)
}

internal fun Conversation.agyQuestion(message: UIMessage): UIMessage? {
    val nodes = messageNodes.withoutLocalCommands()
    val index = nodes.indexOfFirst { it.currentMessage.id == message.id }
    if (index < 0 || message.isContextCheckpoint) return null
    val owner = cliSession?.agyQuestionByAnswer?.get(nodes[index].id.toString())
    val question = when {
        message.role == MessageRole.USER -> index
        owner != null -> nodes.indexOfFirst { it.id.toString() == owner }
        else -> index - 1
    }
    return nodes.getOrNull(question)?.currentMessage?.takeIf { it.role == MessageRole.USER && !it.isContextCheckpoint }
}

internal fun Conversation.agyFollowing(question: UIMessage): List<Uuid> {
    val nodes = messageNodes.withoutLocalCommands()
    val start = nodes.indexOfFirst { it.currentMessage.id == question.id } + 1
    val direct = nodes.getOrNull(start)?.currentMessage
    val skip = if (direct?.role == MessageRole.ASSISTANT && agyQuestion(direct)?.id == question.id) 1 else 0
    return nodes.drop(start + skip).map { it.currentMessage.id }
}

private fun UIMessage.bodyStart(): Int =
    if (role == MessageRole.ASSISTANT) parts.indexOfLast { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool } + 1 else 0

private fun Conversation.dependentSummaries(index: Int): List<MessageNode> {
    val source = messageNodes[index]
    val positions = messageNodes.withIndex().associate { it.value.id to it.index }
    val affected = mutableSetOf(source.id)
    val result = mutableListOf<MessageNode>()
    var previous = -1
    for ((position, node) in messageNodes.withIndex()) {
        val summary = node.currentMessage
        if (!summary.activeCheckpoint) continue
        val meta = summary.checkpointMeta
        if (position > index && !summary.isClearContextCheckpoint) {
            val start = meta?.rangeStartNodeId?.let(positions::get) ?: if (meta?.fromOriginal == true) 0 else previous + 1
            val end = meta?.rangeEndNodeId?.let(positions::get) ?: position - 1
            val prior = meta?.supersededCheckpointNodeId ?: messageNodes.getOrNull(previous)?.id
            val inherits = meta?.fromOriginal != true && prior in affected &&
                messageNodes.getOrNull(previous)?.currentMessage?.isClearContextCheckpoint != true
            if (inherits || !source.currentMessage.isContextCheckpoint && index in start..end) {
                result += node
                affected += node.id
            }
        }
        previous = position
    }
    return result
}

internal fun Conversation.affectedByEdit(messageId: Uuid, replacement: UIMessage? = null): List<MessageNode> {
    if (cliSession?.agentId != me.rerere.rikkihub.data.cli.CliAgent.AGY) {
        return affectedCheckpointsForMessage(messageNodes, messageId)
    }
    val index = messageNodes.indexOfFirst { it.currentMessage.id == messageId }
    if (index < 0 || isAgyLocalCommand(messageId)) return emptyList()
    val current = messageNodes[index].currentMessage
    if (current.isContextCheckpoint || replacement != null &&
        current.role == replacement.role && current.parts.sameAgyParts(replacement.parts) &&
        current.stopReason == replacement.stopReason && current.cliHistoryStatus == replacement.cliHistoryStatus
    ) return emptyList()
    return dependentSummaries(index)
}

internal fun List<MessageNode>.summarySource(index: Int): String {
    val summary = this[index].currentMessage
    val meta = summary.checkpointMeta
    val before = subList(0, index)
    val prior = before.indexOfLast { it.currentMessage.activeCheckpoint }
    val start = meta?.rangeStartNodeId?.let { id -> before.indexOfFirst { it.id == id }.takeIf { it >= 0 } }
        ?: if (meta?.fromOriginal == true) 0 else prior + 1
    val end = meta?.rangeEndNodeId?.let { id -> before.indexOfFirst { it.id == id }.takeIf { it >= 0 } } ?: index - 1
    val messages = before.filterIndexed { i, node ->
        if (node.currentMessage.isContextCheckpoint) i == prior && meta?.fromOriginal != true
        else i in start..end
    }.withoutLocalCommands().map { it.currentMessage }
    return CliPrompts.historyFingerprint(messages)
}

internal fun Conversation.markDependentSummaries(nodeIndex: Int): Conversation {
    val affected = dependentSummaries(nodeIndex).mapTo(HashSet()) { it.id }
    if (affected.isEmpty()) return this
    return copy(messageNodes = messageNodes.map { node ->
        if (node.id !in affected) node else node.copy(messages = node.messages.mapIndexed { i, message ->
            if (i == node.selectIndex) message.copy(cliHistoryStatus = "stale") else message
        })
    })
}

internal fun UIMessage.agyBodyParts() =
    parts.drop(bodyStart()).filterIsInstance<UIMessagePart.Text>().map { it.text }

internal fun UIMessage.agyRevisionText(): String? {
    if (isSynthetic || isContextCheckpoint || role != MessageRole.USER && role != MessageRole.ASSISTANT) return null
    return agyBodyParts().joinToString("")
        .takeIf { it.isNotBlank() }
}

internal fun UIMessage.isAgyAttachmentOnlyUser(): Boolean =
    !isSynthetic && !isContextCheckpoint && role == MessageRole.USER &&
        agyRevisionText() == null && parts.any { it.agyFileUrl != null }

internal fun UIMessage.canEditAgyMessage(): Boolean =
    agyRevisionText() != null || isAgyAttachmentOnlyUser()

internal fun extractAgyEditedFragments(
    original: UIMessage,
    editedParts: List<UIMessagePart>,
): List<String>? {
    if (!original.canEditAgyMessage()) return null
    val bodyCount = original.agyBodyParts().size
    if (editedParts.all { it is UIMessagePart.Text }) {
        val texts = editedParts.map { (it as UIMessagePart.Text).text }
        return texts.takeIf { it.size == 1 || (bodyCount > 0 && it.size == bodyCount) }
    }
    val origStart = original.bodyStart()
    val editStart = if (original.role == MessageRole.ASSISTANT) {
        editedParts.indexOfLast { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool } + 1
    } else 0
    val origPrefix = original.parts.take(origStart).filterNot { it is UIMessagePart.Reasoning }
    val editPrefix = editedParts.take(editStart).filterNot { it is UIMessagePart.Reasoning }
    if (!origPrefix.sameAgyParts(editPrefix)) return null

    fun splitByFixed(parts: List<UIMessagePart>): Pair<List<UIMessagePart>, List<List<String>>> {
        val fixed = mutableListOf<UIMessagePart>()
        val gaps = mutableListOf(mutableListOf<String>())
        for (part in parts) {
            when (part) {
                is UIMessagePart.Reasoning -> continue
                is UIMessagePart.Text -> gaps.last().add(part.text)
                else -> {
                    fixed.add(part)
                    gaps.add(mutableListOf())
                }
            }
        }
        return fixed to gaps
    }

    val (origFixed, origGaps) = splitByFixed(original.parts.drop(origStart))
    val (editFixed, editGaps) = splitByFixed(editedParts.drop(editStart))
    if (!origFixed.sameAgyParts(editFixed)) return null
    if (bodyCount == 0) {
        return listOf(editGaps.flatten().joinToString(""))
    }
    val fragments = mutableListOf<String>()
    for (g in origGaps.indices) {
        val expected = origGaps[g].size
        val actual = editGaps[g]
        when {
            expected == 0 && actual.isEmpty() -> Unit
            expected == 0 -> return null
            actual.size == expected -> fragments.addAll(actual)
            expected == 1 && actual.isEmpty() -> fragments.add("")
            else -> return null
        }
    }
    return fragments
}

/** The editor owns only the final prose. Attachments and completed actions come from the saved version. */
internal fun UIMessage.withAgyBody(body: String, fragments: List<String> = emptyList()): List<UIMessagePart> {
    val currentText = agyRevisionText().orEmpty()
    val unchanged = if (fragments.isEmpty()) body == currentText && (currentText.isNotEmpty() || !isAgyAttachmentOnlyUser())
        else fragments == agyBodyParts()
    if (unchanged) return parts.filterNot { it is UIMessagePart.Reasoning }
    val start = bodyStart()
    val existingTextSlots = parts.drop(start).count { it is UIMessagePart.Text }
    if (existingTextSlots == 0) {
        val preserved = parts.filterNot { it is UIMessagePart.Reasoning }
        val inserted = if (fragments.isNotEmpty()) fragments else listOf(body)
        return buildList {
            val head = inserted.firstOrNull().orEmpty()
            if (head.isNotEmpty()) add(UIMessagePart.Text(head))
            addAll(preserved)
            for (extra in inserted.drop(1)) {
                if (extra.isNotEmpty()) add(UIMessagePart.Text(extra))
            }
        }
    }
    var slot = 0
    return buildList {
        for ((index, part) in parts.withIndex()) {
            when {
                part is UIMessagePart.Reasoning -> continue
                index < start || part !is UIMessagePart.Text -> add(part)
                fragments.isNotEmpty() -> {
                    if (slot < fragments.size) add(UIMessagePart.Text(fragments[slot]))
                    slot++
                }
                slot++ == 0 -> if (body.isNotEmpty()) add(UIMessagePart.Text(body))
            }
        }
        if (fragments.isNotEmpty() && slot < fragments.size) {
            for (extra in fragments.drop(slot)) {
                if (extra.isNotEmpty()) add(UIMessagePart.Text(extra))
            }
        }
    }
}

internal fun Conversation.editAgyText(messageId: Uuid, text: String, fragments: List<String> = emptyList()): Conversation {
    val node = checkNotNull(getMessageNodeByMessageId(messageId))
    val original = node.currentMessage
    val allowsEmpty = original.role == MessageRole.USER && original.parts.any { it.agyFileUrl != null } &&
        original.agyRevisionText() != null
    require(original.id == messageId && original.canEditAgyMessage() && (text.isNotBlank() || allowsEmpty))
    require(!isAgyLocalCommand(messageId) && CompanionRevision.of(original)?.complete != false)
    val (versions, _) = applyEditedMessageNodes(messageNodes, messageId, original.withAgyBody(text, fragments), isCli = false)
    val commandLike = CliInput.hasCommandHead(text) || fragments.firstOrNull { it.isNotBlank() }?.let(CliInput::hasCommandHead) == true
    val updated = versions.map {
        if (it.id != node.id) it else {
            val replacement = it.currentMessage.copy(
                parts = CliInput.stripAgyCommand(it.currentMessage.parts.withoutMessageRecord(CompanionRevision.KEY)),
                literalInput = original.literalInput || original.role == MessageRole.USER && commandLike,
                chatModelOverrideId = original.chatModelOverrideId,
                cliToolScope = original.cliToolScope,
                cliHistoryStatus = original.cliHistoryStatus?.takeIf { original.role == MessageRole.USER },
            )
            it.copy(messages = node.messages + replacement)
        }
    }
    return copy(messageNodes = updated)
}

/** Native history has no rows for local terminal commands. An interrupted question may lack its answer row in Room. */
internal class AgyHistoryEdit(
    before: Conversation,
    after: Conversation,
    omitLastQuestion: Boolean,
) {
    private val beforeNodes = before.messageNodes.withoutLocalCommands()
    private val nodes = after.messageNodes.withoutLocalCommands()
    private val old = before.messageNodes.associateBy { it.id }
    private val afterById = after.messageNodes.associateBy { it.id }
    private val checkpointEnd = nodes.indexOfLast { it.currentMessage.isContextCheckpoint } + 1
    private val beforeCheckpointEnd = beforeNodes.indexOfLast { it.currentMessage.isContextCheckpoint } + 1
    // A native compaction retains the earlier steps under the same session ID.
    // Only the model-facing selection starts at the latest Room checkpoint.
    private val beforeNonCheckpoint = beforeNodes.filterNot { it.currentMessage.isContextCheckpoint }
    private val afterNonCheckpoint = nodes.filterNot { it.currentMessage.isContextCheckpoint }
    private val omittedId = if (omitLastQuestion) beforeNonCheckpoint.lastOrNull()?.id else null
    private val beforeTimeline = if (omittedId != null) beforeNonCheckpoint.dropLast(1) else beforeNonCheckpoint
    private val timeline = if (omittedId != null && afterNonCheckpoint.lastOrNull()?.id == omittedId) {
        afterNonCheckpoint.dropLast(1)
    } else afterNonCheckpoint

    val deletedNodeIds: Set<Uuid> =
        beforeTimeline.mapTo(linkedSetOf()) { it.id } - timeline.mapTo(hashSetOf()) { it.id }

    val sameLayout: Boolean = beforeTimeline.map { it.id } == timeline.map { it.id }

    val isDeletionOnly: Boolean = deletedNodeIds.isNotEmpty() && run {
        var pos = 0
        timeline.all { node ->
            while (pos < beforeTimeline.size && beforeTimeline[pos].id != node.id) pos++
            pos < beforeTimeline.size && run { pos++; true }
        }
    }

    val compatibleLayout: Boolean = sameLayout || isDeletionOnly

    val changedBehindCheckpoint = nodes.take(checkpointEnd).any {
        !it.currentMessage.isContextCheckpoint && old[it.id]?.currentMessage?.id != it.currentMessage.id
    } || beforeNodes.take(beforeCheckpointEnd).any {
        !it.currentMessage.isContextCheckpoint && it.id in deletedNodeIds
    }
    val changedVersion = deletedNodeIds.isNotEmpty() || timeline.any { old[it.id]?.currentMessage?.id != it.currentMessage.id }
    val changedBody = deletedNodeIds.isNotEmpty() || timeline.any {
        val previous = old[it.id]?.currentMessage ?: return@any true
        previous.id != it.currentMessage.id && (!previous.parts.sameAgyParts(it.currentMessage.parts) ||
            previous.agyRevisionText() != it.currentMessage.agyRevisionText() ||
            previous.stopReason != it.currentMessage.stopReason || previous.cliHistoryStatus != it.currentMessage.cliHistoryStatus)
    }
    private val carriedByQuestion = before.cliSession?.agyCarriedByQuestion.orEmpty()
    private val carriedNodeIds = carriedByQuestion.values.flatten().toSet()
    private val carriedMsgIds = before.cliSession?.agyCarried.orEmpty()
    private val beforeQuestions = beforeTimeline.indices.filter {
        beforeTimeline[it].role == MessageRole.USER &&
            beforeTimeline[it].currentMessage.cliHistoryStatus != "unsent" &&
            beforeTimeline[it].id.toString() !in carriedNodeIds &&
            beforeTimeline[it].currentMessage.id.toString() !in carriedMsgIds
    }
    private val firstNative = before.cliSession?.agyFirstNode
    private val copies = before.cliSession?.agyHistoryCopies.orEmpty()
    private val earlierBoundary = beforeNodes.let { all ->
        val boundary = all.indices.lastOrNull { index ->
            all[index].currentMessage.activeCheckpoint || (index > 0 &&
                all[index].role == MessageRole.ASSISTANT && all[index - 1].role == MessageRole.ASSISTANT)
        } ?: -1
        all.drop(boundary + 1).firstOrNull { it.role == MessageRole.USER }?.id
    }

    val selected = after.copy(messageNodes = nodes).activeHistory().let { active ->
        if (omittedId != null && afterNonCheckpoint.lastOrNull()?.id == omittedId) active.dropLast(1) else active
    }

    private val beforeTranscriptNumbers by lazy {
        val beforeActive = before.copy(messageNodes = beforeNodes).activeHistory().let { active ->
            if (omittedId != null) active.dropLast(1) else active
        }
        CliPrompts.transcript(beforeActive).associate { it.messageId to it.number }
    }

    val selectionHash: String by lazy {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(value: String) {
            val bytes = value.encodeToByteArray()
            digest.update(byteArrayOf(
                (bytes.size ushr 24).toByte(), (bytes.size ushr 16).toByte(),
                (bytes.size ushr 8).toByte(), bytes.size.toByte(),
            ))
            digest.update(bytes)
        }
        add("agy-selection-v1")
        for (node in timeline) {
            val msg = node.currentMessage
            add(node.id.toString())
            add(msg.id.toString())
            add(msg.role.name)
            add(msg.agyRevisionText().orEmpty())
            add(msg.stopReason?.name.orEmpty())
            add(msg.cliHistoryStatus.orEmpty())
            for (part in msg.parts) {
                if (part.agyFileUrl != null) add(part.agyFileDigest ?: part.agyFileUrl.orEmpty())
            }
        }
        digest.digest().toHexString()
    }

    private fun firstTurn(turns: Int): Int {
        if (turns == 0 && beforeQuestions.isEmpty()) return 0
        require(turns > 0 && beforeQuestions.size >= turns)
        val explicit = firstNative?.let { id -> beforeQuestions.indexOfFirst { beforeTimeline[it].id.toString() == id } }
            ?.takeIf { it >= 0 && beforeQuestions.size - it == turns }
        if (explicit != null) return explicit
        if (turns == beforeQuestions.size) return 0
        val boundary = beforeQuestions.indexOfFirst { beforeTimeline[it].id == earlierBoundary }
        if (boundary >= 0 && beforeQuestions.size - boundary == turns) return boundary
        return beforeQuestions.size - turns
    }

    fun turnsBefore(question: Uuid, turns: Int): Int {
        val first = firstTurn(turns)
        val target = beforeQuestions.indexOfFirst { beforeTimeline[it].currentMessage.id == question }
        require(first >= 0 && target >= first)
        return target - first
    }

    private fun entry(position: Int, turnIndex: Int?): Entry {
        val beforeNode = beforeTimeline[position]
        val original = beforeNode.currentMessage
        val currentNode = afterById[beforeNode.id]
        fun fixed(message: UIMessage) = message.parts.filterNot { it is UIMessagePart.Text || it is UIMessagePart.Reasoning }
        val other = fixed(original)
        if (currentNode == null) {
            return Entry(
                assistant = original.role == MessageRole.ASSISTANT,
                before = original.agyRevisionText().orEmpty(),
                after = original.agyRevisionText().orEmpty(),
                selectionChanged = true,
                mixed = other.isNotEmpty(),
                interrupted = original.stopReason != null || original.cliHistoryStatus == "uncertain",
                stoppedAfter = original.stopReason != null || original.cliHistoryStatus == "uncertain",
                transcriptNumber = beforeTranscriptNumbers[original.id],
                originalTextParts = if (original.role == MessageRole.USER && other.isNotEmpty()) {
                    original.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
                } else emptyList(),
                historyCopy = copies[beforeNode.id.toString()],
                deleted = true,
                turnIndex = turnIndex,
            )
        }
        val current = currentNode.currentMessage
        val changed = original.id != current.id
        val from = original.agyRevisionText().orEmpty()
        val to = if (changed) current.agyRevisionText().orEmpty() else from
        if (changed) {
            val allowsEmptyText = original.role == MessageRole.USER && other.isNotEmpty()
            require(original.role == current.role &&
                (from.isNotEmpty() || allowsEmptyText) &&
                (to.isNotEmpty() || allowsEmptyText) &&
                other.sameAgyParts(fixed(current)))
        }
        return Entry(
            assistant = current.role == MessageRole.ASSISTANT,
            before = from,
            after = to,
            selectionChanged = changed,
            mixed = other.isNotEmpty(),
            interrupted = original.stopReason != null || original.cliHistoryStatus == "uncertain",
            stoppedAfter = current.stopReason != null || current.cliHistoryStatus == "uncertain",
            transcriptNumber = if (changed) CliPrompts.transcript(selected).find { it.messageId == current.id }?.number else null,
            textParts = if (changed && current.role == MessageRole.USER) {
                current.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
            } else emptyList(),
            originalTextParts = if (original.role == MessageRole.USER && other.isNotEmpty()) {
                original.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
            } else emptyList(),
            historyCopy = copies[beforeNode.id.toString()],
            deleted = false,
            turnIndex = turnIndex,
        )
    }

    private fun carriedPositionsFor(turnIndex: Int): List<Int> {
        val questionPos = beforeQuestions[turnIndex]
        val hostNodeId = beforeTimeline[questionPos].id.toString()
        val explicit = carriedByQuestion[hostNodeId]
        if (explicit != null) {
            val posByNodeId = beforeTimeline.withIndex().associate { it.value.id.toString() to it.index }
            return explicit.mapNotNull { cid ->
                posByNodeId[cid]?.takeIf { it < questionPos && beforeTimeline[it].role == MessageRole.USER }
            }
        }
        val prevTurnEnd = if (turnIndex > 0) beforeQuestions[turnIndex - 1] + 1 else 0
        return (prevTurnEnd until questionPos).filter { pos ->
            val node = beforeTimeline[pos]
            node.role == MessageRole.USER &&
                node.currentMessage.cliHistoryStatus != "unsent" &&
                (node.id.toString() in carriedNodeIds || node.currentMessage.id.toString() in carriedMsgIds)
        }
    }

    private fun userGroupEntry(turnIndex: Int, nativeTurn: Int): Entry {
        val questionPos = beforeQuestions[turnIndex]
        val carried = carriedPositionsFor(turnIndex)
        if (carried.isEmpty()) return entry(questionPos, nativeTurn)
        val groupPositions = carried + questionPos
        val hostNode = beforeTimeline[questionPos]
        val beforeMsgs = groupPositions.map { beforeTimeline[it].currentMessage }
        val afterMsgs = groupPositions.mapNotNull { pos -> afterById[beforeTimeline[pos].id]?.currentMessage }
        fun fixed(message: UIMessage) = message.parts.filterNot { it is UIMessagePart.Text || it is UIMessagePart.Reasoning }
        fun joinGroup(msgs: List<UIMessage>): String = buildString {
            for (i in msgs.indices) {
                append(msgs[i].agyRevisionText().orEmpty())
                if (i < msgs.lastIndex) append("\n\n")
            }
        }
        fun groupTextGaps(msgs: List<UIMessage>): List<String> {
            val gaps = mutableListOf(StringBuilder())
            for ((idx, msg) in msgs.withIndex()) {
                for (part in msg.parts) when (part) {
                    is UIMessagePart.Reasoning -> continue
                    is UIMessagePart.Text -> gaps.last().append(part.text)
                    else -> gaps.add(StringBuilder())
                }
                if (idx < msgs.lastIndex) gaps.last().append("\n\n")
            }
            return gaps.map { it.toString() }
        }
        val fixedBefore = beforeMsgs.flatMap(::fixed)
        val from = joinGroup(beforeMsgs)
        if (afterMsgs.isEmpty()) {
            return Entry(
                assistant = false,
                before = from,
                after = from,
                selectionChanged = true,
                mixed = fixedBefore.isNotEmpty(),
                interrupted = hostNode.currentMessage.stopReason != null || hostNode.currentMessage.cliHistoryStatus == "uncertain",
                stoppedAfter = hostNode.currentMessage.stopReason != null || hostNode.currentMessage.cliHistoryStatus == "uncertain",
                transcriptNumber = beforeTranscriptNumbers[hostNode.currentMessage.id],
                originalTextParts = if (fixedBefore.isNotEmpty()) groupTextGaps(beforeMsgs) else emptyList(),
                historyCopy = copies[hostNode.id.toString()],
                deleted = true,
                turnIndex = nativeTurn,
            )
        }
        val changed = groupPositions.any { pos ->
            val beforeNode = beforeTimeline[pos]
            beforeNode.id in deletedNodeIds || afterById[beforeNode.id]?.currentMessage?.id != beforeNode.currentMessage.id
        }
        val fixedAfter = afterMsgs.flatMap(::fixed)
        val to = if (changed) joinGroup(afterMsgs) else from
        if (changed) {
            val allowsEmpty = fixedBefore.isNotEmpty()
            require((from.isNotEmpty() || allowsEmpty) && (to.isNotEmpty() || allowsEmpty) &&
                fixedBefore.sameAgyParts(fixedAfter))
        }
        val survivingHost = afterById[hostNode.id]?.currentMessage ?: afterMsgs.last()
        return Entry(
            assistant = false,
            before = from,
            after = to,
            selectionChanged = changed,
            mixed = fixedBefore.isNotEmpty(),
            interrupted = hostNode.currentMessage.stopReason != null || hostNode.currentMessage.cliHistoryStatus == "uncertain",
            stoppedAfter = survivingHost.stopReason != null || survivingHost.cliHistoryStatus == "uncertain",
            transcriptNumber = if (changed) CliPrompts.transcript(selected).find { it.messageId == survivingHost.id }?.number else null,
            textParts = if (changed && fixedBefore.isNotEmpty()) groupTextGaps(afterMsgs) else emptyList(),
            originalTextParts = if (fixedBefore.isNotEmpty()) groupTextGaps(beforeMsgs) else emptyList(),
            historyCopy = copies[hostNode.id.toString()],
            deleted = false,
            turnIndex = nativeTurn,
        )
    }

    private fun answers(turn: Int): List<Int> {
        val end = beforeQuestions.getOrNull(turn + 1) ?: beforeTimeline.size
        return (beforeQuestions[turn] + 1 until end).filter { beforeTimeline[it].role == MessageRole.ASSISTANT }
    }

    fun nativeRows(turns: Int, includeEarlier: Boolean, earlier: (List<UIMessage>) -> String): List<Entry> {
        if (turns == 0 && beforeQuestions.isEmpty() && beforeTimeline.all { it.role == MessageRole.ASSISTANT }) {
            return beforeTimeline.indices.map { entry(it, -1) }
        }
        val offset = firstTurn(turns)
        val first = beforeQuestions[offset]
        val firstGroupStart = carriedPositionsFor(offset).minOrNull() ?: first
        val includeLeading = offset == 0 && firstGroupStart > 0 && beforeTimeline.take(firstGroupStart).all { it.role == MessageRole.ASSISTANT }
        val groupedUserPositions = mutableSetOf<Int>()
        var expectedGroupedMutations = 0
        val target = buildList {
            if (includeLeading) {
                for (i in 0 until firstGroupStart) add(entry(i, -1))
            }
            for (turn in offset until beforeQuestions.size) {
                val nativeTurn = turn - offset
                val questionPos = beforeQuestions[turn]
                val carried = carriedPositionsFor(turn)
                val group = carried + questionPos
                groupedUserPositions.addAll(group)
                if (group.any { pos ->
                        val node = beforeTimeline[pos]
                        node.id in deletedNodeIds || afterById[node.id]?.currentMessage?.id != node.currentMessage.id
                    }) expectedGroupedMutations++
                val userEntry = userGroupEntry(turn, nativeTurn)
                add(userEntry)
                val turnAnswers = answers(turn)
                if (turnAnswers.isEmpty()) {
                    if (!userEntry.deleted) add(Entry(true, "", interrupted = true, turnIndex = nativeTurn))
                } else {
                    for (ans in turnAnswers) add(entry(ans, nativeTurn))
                }
            }
        }
        val nativeStartPos = if (includeLeading) 0 else minOf(first, firstGroupStart)
        val otherMutations = (nativeStartPos until beforeTimeline.size).count { pos ->
            if (pos in groupedUserPositions) return@count false
            val node = beforeTimeline[pos]
            node.id in deletedNodeIds || afterById[node.id]?.currentMessage?.id != node.currentMessage.id
        }
        require(target.count { it.selectionChanged } == expectedGroupedMutations + otherMutations)
        val changedPrefix = (0 until nativeStartPos).firstOrNull { index ->
            val node = beforeTimeline[index]
            node.id in deletedNodeIds || afterById[node.id]?.currentMessage?.id != node.currentMessage.id
        }
        if (changedPrefix == null && !includeEarlier) return target
        val deletedPrefix = beforeTimeline.take(nativeStartPos).count { it.id in deletedNodeIds }
        val prefix = selected.take((selected.size - timeline.size + nativeStartPos - deletedPrefix).coerceAtLeast(0))
        if (prefix.isEmpty()) return target
        val hostIndex = target.indexOfFirst { !it.assistant && !it.deleted }
        if (hostIndex < 0) return target
        return target.toMutableList().apply {
            this[hostIndex] = target[hostIndex].copy(
                earlier = earlier(prefix),
                selectionChanged = true,
                earlierChange = changedPrefix?.let { entry(it, -1) },
            )
        }
    }

    fun nativeStart(turns: Int, selectedCount: Int): Int {
        val start = (beforeTimeline.size - selectedCount).coerceAtLeast(0)
        if (turns == 0 && beforeQuestions.isEmpty()) {
            return beforeTimeline.indices.count { it < start }
        }
        val offset = firstTurn(turns)
        val first = beforeQuestions[offset]
        val firstGroupStart = carriedPositionsFor(offset).minOrNull() ?: first
        var dropped = 0
        if (offset == 0 && firstGroupStart > 0 && beforeTimeline.take(firstGroupStart).all { it.role == MessageRole.ASSISTANT }) {
            for (i in 0 until firstGroupStart) {
                if (i >= start) return dropped
                dropped++
            }
        }
        for (turn in offset until beforeQuestions.size) {
            val turnStart = minOf(beforeQuestions[turn], carriedPositionsFor(turn).minOrNull() ?: beforeQuestions[turn])
            if (turnStart >= start) break
            dropped++
            val turnAnswers = answers(turn)
            if (turnAnswers.isEmpty()) {
                if (beforeQuestions[turn] < start) dropped++
            } else {
                for (ans in turnAnswers) {
                    if (ans >= start) return dropped
                    dropped++
                }
            }
        }
        return dropped
    }
}

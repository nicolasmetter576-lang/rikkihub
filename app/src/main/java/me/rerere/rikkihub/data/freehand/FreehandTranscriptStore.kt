package me.rerere.rikkihub.data.freehand

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.isContextLengthError
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.service.WorkRun
import me.rerere.workspace.WorkspaceSafeDelete
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.uuid.Uuid

@Serializable
internal data class FreehandMemorySummary(
    val active: Boolean,
    val canUndo: Boolean,
    val omittedTurnCount: Int,
    val customBlockCount: Int,
    val attachedImageCount: Int,
    val messages: List<Preview>,
    val pending: Boolean = false,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val retainedDisplay: Boolean = false,
) {
    @Serializable
    data class Preview(val role: String, val text: String)
}

internal fun freehandDigest(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

internal fun Throwable.isFreehandHistoryError(): Boolean {
    if (isContextLengthError()) return false
    val http = generateSequence(this) { it.cause }.filterIsInstance<HttpException>().firstOrNull() ?: return false
    if (http.statusCode != 400) return false
    val text = http.message.orEmpty().lowercase()
    if (listOf("rate limit", "too large", "too long", "content_filter", "content filter", "safety", "refusal",
            "max_tokens", "context length", "context_length", "moderation", "invalid image").any { it in text }) return false
    return listOf("invalid message", "invalid history", "messages must", "roles must", "tool_use_id",
        "tool_result", "tool_call_id", "tool_calls must", "function response", "function call turn",
        "thought_signature", "thought signature", "thinking block", "reasoning item").any { it in text }
}

internal val UIMessagePart.isFreehandDelivery: Boolean
    get() = this is UIMessagePart.Text && metadata?.get(WorkRun.DELIVERY) == JsonPrimitive(true)

@OptIn(ExperimentalSerializationApi::class)
internal class FreehandTranscriptStore(
    private val root: File,
    private val workspaceId: String,
    private val conversationId: String,
    private val hostIdentity: String,
    private val userPolicyStamp: String,
    /** 2.164 及以前的工作稿用的标记，内容包含当时的模型。对得上就继续使用，下次保存换成新标记。 */
    private val legacyPolicyStamp: String? = null,
) {
    @Serializable
    private data class Anchor(
        val count: Int, val partCount: Int, val branchAnchorHash: String, val userPolicyStamp: String, val hostIdentity: String,
    )

    @Serializable
    private data class FreehandTranscriptRevision(
        val anchor: Anchor, val messages: List<UIMessage>, val omittedTurnCount: Int,
        val customBlockCount: Int, val attachedImageCount: Int,
        val deliveries: Set<String> = emptySet(),
        @EncodeDefault(EncodeDefault.Mode.NEVER) val origins: List<List<Int?>> = emptyList(),
        /** 这份工作稿属于哪些回答。正在用的那份对不上时，用它决定别的版本能不能接着用。 */
        @EncodeDefault(EncodeDefault.Mode.NEVER) val replies: Set<Uuid> = emptySet(),
        /** 提出的先后，越晚越大。同一条路径上有几份都对得上时取最晚的。 */
        @EncodeDefault(EncodeDefault.Mode.NEVER) val order: Int = 0,
    )

    @Serializable
    private data class Retained(
        val checkpoint: Uuid,
        val display: ContextDisplay,
        val digests: Map<String, String>,
    )

    /**
     * 存起来的版本和正在用的那份大多相同，写文件时相同的消息只写一次。[revisions] 不带消息，
     * [messages] 是它们在「正在用的、上一份、[extra]」依次相连之后的下标。
     */
    @Serializable
    private data class Parked(
        val revisions: List<FreehandTranscriptRevision>, val messages: List<List<Int>>, val extra: List<UIMessage>,
    )

    @Serializable
    private data class State(
        val current: FreehandTranscriptRevision?,
        val previous: FreehandTranscriptRevision? = null,
        val pending: FreehandTranscriptRevision? = null,
        /** 别的版本的工作稿，刚离开的在前。文件里是 [packed]。 */
        @Transient val parked: List<FreehandTranscriptRevision> = emptyList(),
        @EncodeDefault(EncodeDefault.Mode.NEVER) val packed: Parked? = null,
        /** 对话还有别的版本，接受 [pending] 时不能丢掉 [previous]，那些版本可能还在用它。 */
        @EncodeDefault(EncodeDefault.Mode.NEVER) val keepPrevious: Boolean = false,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val retained: List<Retained> = emptyList(),
    ) {
        val own get() = listOfNotNull(current, previous)

        fun pack(): State {
            if (parked.isEmpty()) return this
            val written = own.flatMap { it.messages }
            val positions = hashMapOf<UIMessage, Int>()
            written.forEachIndexed { index, message -> positions.putIfAbsent(message, index) }
            val extra = mutableListOf<UIMessage>()
            val messages = parked.map { revision ->
                revision.messages.map { positions.getOrPut(it) { extra += it; written.size + extra.lastIndex } }
            }
            return copy(packed = Parked(parked.map { it.copy(messages = emptyList()) }, messages, extra))
        }

        fun unpack(): State {
            if (packed == null) return this
            val written = own.flatMap { it.messages } + packed.extra
            return copy(packed = null, parked = packed.revisions.mapIndexed { index, revision ->
                revision.copy(messages = packed.messages[index].map { written[it] })
            })
        }
    }

    private val canonicalRoot = root.canonicalFile
    private val stateFile = File(canonicalRoot, "freehand-memory/$workspaceId/$conversationId.json")
    val exchange = File(canonicalRoot, "freehand-exchange/$workspaceId/$conversationId")
    private val images = File(canonicalRoot, "freehand-images/$workspaceId/$conversationId")
    private var loaded = false
    private var state: State? = null

    // A handoff appends an event to an existing tool receipt without editing the chat branch.
    private fun deliveries(history: List<UIMessage>) = history.flatMap { message ->
        message.parts.flatMap { if (it is UIMessagePart.Tool) it.output else listOf(it) }
            .filterIsInstance<UIMessagePart.Text>().filter { it.isFreehandDelivery }
    }

    private fun anchor(history: List<UIMessage>, policyStamp: String = userPolicyStamp): Anchor {
        val hash = freehandDigest(buildString {
            append(hostIdentity).append(policyStamp)
            for (message in history) {
                append(message.id).append(message.role).append(message.isContextCheckpoint)
                val original = message.parts.map { part ->
                    if (part is UIMessagePart.Tool && part.output.any { it.isFreehandDelivery }) {
                        part.copy(output = part.output.filterNot { it.isFreehandDelivery })
                    } else part
                }
                val content = MessageDigest.getInstance("SHA-256")
                JsonInstant.encodeToStream(original, object : OutputStream() {
                    override fun write(b: Int) = content.update(b.toByte())
                    override fun write(b: ByteArray, off: Int, len: Int) = content.update(b, off, len)
                })
                append(content.digest().toHexString())
            }
        })
        return Anchor(history.size, history.lastOrNull()?.parts?.size ?: 0, hash, policyStamp, hostIdentity)
    }

    // A live assistant message grows by appending steps. Only its previously accepted prefix is frozen.
    private fun matches(key: Anchor, history: List<UIMessage>): Boolean {
        if (key.hostIdentity != hostIdentity || history.size < key.count) return false
        if (key.userPolicyStamp != userPolicyStamp && key.userPolicyStamp != legacyPolicyStamp) return false
        val prefix = history.take(key.count).toMutableList()
        val last = prefix.lastOrNull()
        if (last?.role == MessageRole.ASSISTANT) prefix[prefix.lastIndex] = last.copy(parts = last.parts.take(key.partCount))
        return anchor(prefix, key.userPolicyStamp) == key
    }

    private fun read(readOnly: Boolean): State? {
        if (!loaded) {
            loaded = true
            if (stateFile.isFile) {
                state = runCatching {
                    stateFile.inputStream().buffered().use { JsonInstant.decodeFromStream<State>(it) }.unpack()
                }.getOrNull()
                if (state == null && !readOnly) restore()
            }
        }
        return state
    }

    private fun load(history: List<UIMessage>, readOnly: Boolean = false, path: List<UIMessage> = history): State? {
        val old = read(readOnly) ?: return null
        if (old.pending != null && matches(old.pending.anchor, history)) return old
        val accepted = if (old.pending == null) old else old.copy(pending = null, keepPrevious = false)
        if (workspaceId != "chat") {
            if (!readOnly && accepted !== old) save(accepted)
            if (accepted.current != null && matches(accepted.current.anchor, history)) return accepted
            if (!readOnly) restore()
            return null
        }
        val next = accepted.on(history, path)
        if (!readOnly && next != old) saveOrClear(next)
        return next.takeIf { it.current != null }
    }

    private fun FreehandTranscriptRevision.belongsTo(path: List<UIMessage>) = path.any { it.id in replies }

    private fun FreehandTranscriptRevision.without(path: List<UIMessage>) =
        copy(replies = replies - path.mapTo(hashSetOf()) { it.id })

    private val FreehandTranscriptRevision.hasCurrentSettings get() = anchor.userPolicyStamp == userPolicyStamp

    /**
     * 换成 [history] 该用的那份：原文一字未变，并且包含它所属的回答。都对不上就发原文。
     * [path] 是没有按条数截过的当前路径。在这条路径上失效的以后也不能再启用，只留给别的版本。
     * 摘要之前的回答不算，它们只是被摘要盖住，别的版本可能没有这份摘要。
     * 条数上限截掉了开头时，这条路径上对不上的也算失效：窗口不会自己退回去，只有删消息才会让它们又对上。
     */
    private fun State.on(history: List<UIMessage>, path: List<UIMessage>): State {
        val live = current?.takeIf { matches(it.anchor, history) }
        fun FreehandTranscriptRevision.fits() = belongsTo(history) && matches(anchor, history)
        if (live != null && parked.none { it.order > live.order && it.fits() }) return this
        val fitting = (own + parked).filter { it === live || it.fits() }.sortedByDescending { it.order }
        fun List<FreehandTranscriptRevision>.unfit() = filter { item -> fitting.none { it === item } }
        val afterSummary = path.takeLastWhile { !it.isContextCheckpoint }
        val cut = afterSummary.isNotEmpty() && history.none { it.id == afterSummary.first().id }
        // 重答时做出整理的回答已经不在路径上。其他对不上的情况都是作废。
        val void = cut || current != null && live == null && (!current.hasCurrentSettings || current.belongsTo(path))
        val left = own.unfit().filter { it.hasCurrentSettings }.map { it.without(path) } + fitting.drop(2) + parked.unfit().map {
            if (void) it.without(path) else if (!it.hasCurrentSettings) it.without(afterSummary) else it
        }
        return copy(current = fitting.getOrNull(0), previous = fitting.getOrNull(1), parked = left.filter { it.replies.isNotEmpty() })
    }

    private fun saveOrClear(next: State) {
        if (next.current == null && next.pending == null && next.parked.isEmpty() && next.retained.isEmpty()) restore()
        else save(next)
    }

    /**
     * 离开当前版本之前，把正在用的工作稿记下属于哪条回答再存起来，此后没有正在用的。
     * 无论接下来打开哪个版本，都只会用上属于它的那份。
     */
    fun park(history: List<UIMessage>, path: List<UIMessage>) {
        val saved = read(readOnly = false) ?: return
        val settled = saved.copy(pending = null, keepPrevious = false).on(history, path)
        val left = settled.own.filter { it.hasCurrentSettings }.map { revision ->
            if (!matches(revision.anchor, history)) return@map revision.without(path)
            // 整理之后还在增长的就是做出它的回答。没有增长的只是范围里的最后一条，所属的回答在它后面。
            val growing = history.getOrNull(revision.anchor.count - 1)?.takeIf { it.parts.size > revision.anchor.partCount }
            val reply = growing ?: history.getOrNull(revision.anchor.count)
            revision.copy(replies = revision.replies + listOfNotNull(reply?.id))
        }.filter { it.replies.isNotEmpty() }
        val parked = State(null, parked = left + settled.parked, retained = saved.retained)
        if (parked != saved) saveOrClear(parked)
    }

    /** [park] 之后换到 [history]，有属于它的就接着用。还没有按它的设置发送过，这时不作废任何一份。 */
    fun adopt(history: List<UIMessage>) {
        val saved = read(readOnly = false) ?: return
        val next = saved.on(history, emptyList())
        if (next != saved) saveOrClear(next)
    }

    fun hasRevision(history: List<UIMessage>): Boolean = load(history, readOnly = true) != null

    fun hasRetainedDisplay(originals: List<UIMessage>): Boolean {
        val retained = read(readOnly = true)?.retained.orEmpty()
        return retained.isNotEmpty() && originals.any { item -> item.isContextCheckpoint && retained.any { it.checkpoint == item.id } }
    }

    fun editOrigins(history: List<UIMessage>, working: List<UIMessage>): List<List<Int?>> {
        val pending = state?.pending
        if (pending != null && working === pending.messages) return pending.origins
        val saved = load(history, readOnly = true) ?: return emptyList()
        val revision = saved.pending ?: saved.current ?: return emptyList()
        val positions = revision.origins
        val byId = history.associateBy { it.id }
        return working.mapIndexed { index, message ->
            val source = byId[message.id]
            when {
                index < positions.size -> positions[index]
                source == null -> List(message.parts.size) { null }
                index == revision.messages.size && source === history.getOrNull(revision.anchor.count - 1) &&
                    source.role == MessageRole.ASSISTANT -> message.parts.indices.map { it + revision.anchor.partCount }
                source === message -> message.parts.indices.toList()
                else -> matchContextParts(source.parts, message.parts)
            }
        }
    }

    private fun FreehandTranscriptRevision.display(originals: List<UIMessage>, history: List<UIMessage>): ContextDisplay {
        val prefix = history.take(anchor.count).mapIndexed { index, item ->
            if (index == anchor.count - 1 && item.parts.size > anchor.partCount)
                item.copy(parts = item.parts.take(anchor.partCount)) else item
        }
        return contextDisplay(originals, prefix, messages, origins)
    }

    fun display(originals: List<UIMessage>, history: List<UIMessage>): ContextDisplay {
        val saved = read(readOnly = true) ?: return ContextDisplay()
        val live = saved.on(history, originals).current?.display(originals, history) ?: ContextDisplay()
        if (saved.retained.isEmpty()) return live
        val collapsed = linkedSetOf<String>()
        val parts = linkedMapOf<String, List<ContextDisplay.Part>>()
        val notes = mutableListOf<ContextDisplay.Note>()
        val task = originals.indexOfLast { it.isContextTask() }.takeIf { it >= 0 } ?: originals.lastIndex
        val positions = originals.indices.associateBy { originals[it].id.toString() }
        for (past in saved.retained) {
            val end = positions[past.checkpoint.toString()] ?: continue
            if (!originals[end].isContextCheckpoint) continue
            val valid = past.digests.filter { (id, digest) ->
                val index = positions[id] ?: return@filter false
                index < end && index < task && displayDigest(originals[index]) == digest
            }
            past.display.collapsed.filterTo(collapsed) { it in valid }
            parts.putAll(past.display.parts.filterKeys { it in valid })
            past.display.notes.filterTo(notes) { it.after == null || (positions[it.after] ?: end) < end }
        }
        return ContextDisplay(collapsed + live.collapsed, parts + live.parts, notes + live.notes)
    }

    private fun displayDigest(message: UIMessage): String = freehandDigest(buildString {
        append(message.role).append(message.isContextCheckpoint).append(JsonInstant.encodeToString(message.parts))
    })

    fun retainBeforeCheckpoint(originals: List<UIMessage>, history: List<UIMessage>, cut: Int, checkpoint: Uuid) {
        val saved = read(readOnly = true)?.on(history, originals) ?: return
        val display = saved.current?.display(originals, history) ?: ContextDisplay()
        val before = originals.take(cut).associateBy { it.id.toString() }
        val kept = ContextDisplay(
            collapsed = display.collapsed.filterTo(linkedSetOf()) { it in before },
            parts = display.parts.filterKeys { it in before },
            notes = display.notes.filter { it.after == null || it.after in before },
        )
        val ids = kept.collapsed + kept.parts.keys + kept.notes.mapNotNull { it.after }
        val digests = ids.associateWith { displayDigest(before.getValue(it)) }
        val retained = if (kept.isEmpty) saved.retained else saved.retained + Retained(checkpoint, kept, digests)
        val left = (saved.own + saved.parked).map { it.without(originals) }.filter { it.replies.isNotEmpty() }
        saveOrClear(State(null, parked = left, retained = retained))
    }

    fun project(history: List<UIMessage>, readOnly: Boolean = false, path: List<UIMessage> = history): List<UIMessage> {
        val saved = load(history, readOnly, path) ?: return history
        val revision = saved.pending ?: saved.current ?: return history
        val key = revision.anchor
        val prefix = history.take(key.count).mapIndexed { index, message ->
            if (index == key.count - 1) message.copy(parts = message.parts.take(key.partCount)) else message
        }
        val incoming = deliveries(prefix).filterNot { freehandDigest(it.text) in revision.deliveries }
        return buildList {
            for (item in revision.messages) {
                add(if (item.role == MessageRole.USER && item.parts.any { it.isFreehandDelivery }) {
                    item.copy(isSynthetic = true)
                } else item)
            }
            val growing = history.getOrNull(key.count - 1)
            if (growing?.role == MessageRole.ASSISTANT && growing.parts.size > key.partCount) {
                add(growing.copy(parts = growing.parts.drop(key.partCount)))
            }
            addAll(history.drop(key.count))
            for (event in incoming) add(UIMessage(role = MessageRole.USER, parts = listOf(event), isSynthetic = true))
        }
    }

    fun summary(history: List<UIMessage>, projected: List<UIMessage> = project(history, readOnly = true)): FreehandMemorySummary {
        val saved = load(history, readOnly = true)
        val active = saved?.current != null && matches(saved.current.anchor, history)
        val pending = saved?.pending != null
        val effective = saved?.pending ?: saved?.current?.takeIf { active }
        val canUndo = (pending && active) || saved?.previous?.let { matches(it.anchor, history) } == true
        return FreehandMemorySummary(
            active = active,
            canUndo = canUndo,
            omittedTurnCount = effective?.omittedTurnCount ?: 0,
            customBlockCount = effective?.customBlockCount ?: 0,
            attachedImageCount = effective?.attachedImageCount ?: 0,
            messages = projected.map { message ->
                FreehandMemorySummary.Preview(message.role.name.lowercase(), message.parts.joinToString("\n") {
                    when (it) {
                        is UIMessagePart.Text -> it.text
                        is UIMessagePart.Tool -> "${it.toolName} ${it.input}\n" +
                            it.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { part -> part.text }
                        is UIMessagePart.Image -> "[图片]"
                        is UIMessagePart.Document -> "[文件 ${it.fileName}]"
                        else -> "[媒体或推理]"
                    }
                })
            },
            pending = pending,
        )
    }

    fun propose(
        history: List<UIMessage>, edit: FreehandTranscript.Edit, replyId: Uuid? = null,
        path: List<UIMessage> = history, hasOtherVersions: Boolean = false,
    ) {
        load(history, path = path)
        val saved = state ?: State(null)
        val order = if (replyId == null) 0 else (saved.own + saved.parked).maxOfOrNull { it.order + 1 } ?: 1
        val pending = FreehandTranscriptRevision(anchor(history), edit.messages,
            edit.omittedTurnCount, edit.customBlockCount, edit.attachedImageCount,
            deliveries(edit.messages).mapTo(linkedSetOf()) { freehandDigest(it.text) }, edit.origins, setOfNotNull(replyId), order)
        save(saved.copy(pending = pending, keepPrevious = hasOtherVersions))
    }

    fun rollback(error: Throwable): Boolean {
        val saved = state ?: return false
        if (saved.pending == null || !error.isFreehandHistoryError()) return false
        save(saved.copy(pending = null, keepPrevious = false))
        return true
    }

    fun accept() {
        val saved = state ?: return
        val pending = saved.pending ?: return
        val kept = saved.previous?.takeIf { saved.keepPrevious && it.replies.isNotEmpty() }
        save(saved.copy(current = pending, previous = saved.current, pending = null,
            parked = listOfNotNull(kept) + saved.parked, keepPrevious = false))
    }

    fun undo(history: List<UIMessage>, path: List<UIMessage> = history) {
        val saved = load(history, path = path)
        if (saved?.pending != null && saved.current != null && matches(saved.current.anchor, history)) {
            save(saved.copy(pending = null, keepPrevious = false))
            pruneUnusedImages()
            return
        }
        val previous = saved?.previous
        check(saved != null && previous != null && matches(previous.anchor, history)) { "当前分支没有可撤销的整理。" }
        save(saved.copy(current = previous, previous = null, pending = null, keepPrevious = false))
        pruneUnusedImages()
    }

    fun restore() {
        state = null
        loaded = true
        Files.deleteIfExists(stateFile.toPath())
        WorkspaceSafeDelete.deleteTreeNoFollow(images)
        WorkspaceSafeDelete.deleteTreeNoFollow(exchange)
    }

    private fun save(changed: State) {
        val next = changed.copy(parked = changed.parked.take(MAX_ACCEPTED - changed.own.size))
        stateFile.parentFile!!.mkdirs()
        val tmp = File.createTempFile("revision-", ".tmp", stateFile.parentFile)
        try {
            tmp.outputStream().use {
                JsonInstant.encodeToStream(next.pack(), it)
                it.fd.sync()
            }
            Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            state = next
            loaded = true
        } finally {
            tmp.delete()
        }
    }

    fun pruneUnusedImages() {
        if (!loaded || !images.isDirectory) return
        val retained = listOfNotNull(state?.current, state?.previous, state?.pending).flatMap { revision ->
            revision.messages.flatMap { it.parts.filterIsInstance<UIMessagePart.Image>() }.map { it.url }
        }.toSet()
        for (file in images.listFiles().orEmpty()) {
            if ("file://${file.absolutePath}" !in retained) file.delete()
        }
    }

    fun saveImage(write: (OutputStream) -> Unit): UIMessagePart.Image {
        images.mkdirs()
        val temp = File.createTempFile("image-", ".tmp", images)
        try {
            temp.outputStream().buffered().use(write)
            val header = ByteArray(16)
            val count = temp.inputStream().use { it.read(header) }
            val extension = freehandImageExtension(header.copyOf(count.coerceAtLeast(0)))
            val file = File(images, "${temp.nameWithoutExtension}.$extension")
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
            return UIMessagePart.Image("file://${file.absolutePath}", buildJsonObject { put("freehandImage", true) })
        } finally {
            temp.delete()
        }
    }

    companion object {
        /** 已接受的工作稿最多存几份，够四个版本各留两份。 */
        private const val MAX_ACCEPTED = 8

        fun hasManagedState(root: File, id: Uuid) = File(root, "freehand-memory/chat/$id.json").isFile

        fun clear(root: File, conversationId: String? = null, workspaceId: String? = null, keepManagedChat: Boolean = false) {
            for (name in listOf("freehand-memory", "freehand-images", "freehand-exchange", "freehand-outputs")) {
                val base = File(root, name)
                if (conversationId == null) {
                    WorkspaceSafeDelete.deleteTreeNoFollow(if (workspaceId == null) base else File(base, workspaceId))
                } else {
                    for (workspace in base.listFiles().orEmpty()) {
                        if (keepManagedChat && workspace.name == "chat" && name == "freehand-memory") continue
                        val principal = if (name == "freehand-memory") "$conversationId.json" else conversationId
                        workspace.listFiles().orEmpty().filter {
                            it.name == principal || it.name.startsWith("$conversationId.task-")
                        }.forEach { WorkspaceSafeDelete.deleteTreeNoFollow(it) }
                    }
                }
            }
        }
    }
}

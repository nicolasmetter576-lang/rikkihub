package me.rerere.rikkihub.data.freehand

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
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

@Serializable
internal data class FreehandMemorySummary(
    val active: Boolean,
    val canUndo: Boolean,
    val omittedTurnCount: Int,
    val customBlockCount: Int,
    val attachedImageCount: Int,
    val messages: List<Preview>,
    val pending: Boolean = false,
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
    )

    @Serializable
    private data class State(
        val current: FreehandTranscriptRevision?,
        val previous: FreehandTranscriptRevision? = null,
        val pending: FreehandTranscriptRevision? = null,
    )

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

    private fun load(history: List<UIMessage>, readOnly: Boolean = false): State? {
        if (!loaded) {
            loaded = true
            if (stateFile.isFile) {
                state = runCatching {
                    stateFile.inputStream().buffered().use { JsonInstant.decodeFromStream<State>(it) }
                }.getOrNull()
                if (state == null && !readOnly) restore()
            }
        }
        val old = state ?: return null
        if (old.pending != null) {
            if (matches(old.pending.anchor, history)) return old
            if (!readOnly) save(old.copy(pending = null))
        }
        if (old.current == null || !matches(old.current.anchor, history)) {
            if (!readOnly) restore()
            return null
        }
        return old.copy(pending = null)
    }

    fun hasRevision(history: List<UIMessage>): Boolean = load(history, readOnly = true) != null

    fun project(history: List<UIMessage>, readOnly: Boolean = false): List<UIMessage> {
        val saved = load(history, readOnly) ?: return history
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

    fun propose(history: List<UIMessage>, edit: FreehandTranscript.Edit) {
        load(history)
        val pending = FreehandTranscriptRevision(anchor(history), edit.messages,
            edit.omittedTurnCount, edit.customBlockCount, edit.attachedImageCount,
            deliveries(edit.messages).mapTo(linkedSetOf()) { freehandDigest(it.text) })
        save((state ?: State(null)).copy(pending = pending))
    }

    fun rollback(error: Throwable): Boolean {
        val saved = state ?: return false
        if (saved.pending == null || !error.isFreehandHistoryError()) return false
        save(saved.copy(pending = null))
        return true
    }

    fun accept() {
        val pending = state?.pending ?: return
        save(State(pending, state?.current))
    }

    fun undo(history: List<UIMessage>) {
        val saved = load(history)
        if (saved?.pending != null && saved.current != null && matches(saved.current.anchor, history)) {
            save(saved.copy(pending = null))
            pruneUnusedImages()
            return
        }
        val previous = saved?.previous
        check(previous != null && matches(previous.anchor, history)) { "当前分支没有可撤销的整理。" }
        save(State(previous))
        pruneUnusedImages()
    }

    fun restore() {
        state = null
        loaded = true
        Files.deleteIfExists(stateFile.toPath())
        WorkspaceSafeDelete.deleteTreeNoFollow(images)
        WorkspaceSafeDelete.deleteTreeNoFollow(exchange)
    }

    private fun save(next: State) {
        stateFile.parentFile!!.mkdirs()
        val tmp = File.createTempFile("revision-", ".tmp", stateFile.parentFile)
        try {
            tmp.outputStream().use {
                JsonInstant.encodeToStream(next, it)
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
        fun clear(root: File, conversationId: String? = null, workspaceId: String? = null) {
            for (name in listOf("freehand-memory", "freehand-images", "freehand-exchange", "freehand-outputs")) {
                val base = File(root, name)
                if (conversationId == null) {
                    WorkspaceSafeDelete.deleteTreeNoFollow(if (workspaceId == null) base else File(base, workspaceId))
                } else {
                    for (workspace in base.listFiles().orEmpty()) {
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

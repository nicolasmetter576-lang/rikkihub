package me.rerere.rikkihub.data.freehand

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.isContextLengthError
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.WorkspaceSafeDelete
import java.io.File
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

internal class FreehandTranscriptStore(
    private val root: File,
    private val workspaceId: String,
    private val conversationId: String,
    private val hostIdentity: String,
    private val userPolicyStamp: String,
) {
    @Serializable
    private data class Anchor(
        val count: Int, val partCount: Int, val branchAnchorHash: String, val userPolicyStamp: String, val hostIdentity: String,
    )

    @Serializable
    private data class FreehandTranscriptRevision(
        val anchor: Anchor, val messages: List<UIMessage>, val omittedTurnCount: Int,
        val customBlockCount: Int, val attachedImageCount: Int,
    )

    @Serializable
    private data class State(
        val current: FreehandTranscriptRevision,
        val previous: FreehandTranscriptRevision? = null,
    )

    private val canonicalRoot = root.canonicalFile
    private val stateFile = File(canonicalRoot, "freehand-memory/$workspaceId/$conversationId.json")
    val exchange = File(canonicalRoot, "freehand-exchange/$workspaceId/$conversationId")
    private val images = File(canonicalRoot, "freehand-images/$workspaceId/$conversationId")
    private var candidate: FreehandTranscriptRevision? = null
    private var loaded = false
    private var state: State? = null

    private fun anchor(history: List<UIMessage>): Anchor {
        val hash = freehandDigest(buildString {
            append(hostIdentity).append(userPolicyStamp)
            for (message in history) {
                append(message.id).append(message.role).append(message.isContextCheckpoint)
                append(freehandDigest(JsonInstant.encodeToString(message.parts)))
            }
        })
        return Anchor(history.size, history.lastOrNull()?.parts?.size ?: 0, hash, userPolicyStamp, hostIdentity)
    }

    // A live assistant message grows by appending steps. Only its previously accepted prefix is frozen.
    private fun matches(key: Anchor, history: List<UIMessage>): Boolean {
        if (key.hostIdentity != hostIdentity || key.userPolicyStamp != userPolicyStamp || history.size < key.count) return false
        val prefix = history.take(key.count).toMutableList()
        val last = prefix.lastOrNull()
        if (last?.role == MessageRole.ASSISTANT) prefix[prefix.lastIndex] = last.copy(parts = last.parts.take(key.partCount))
        return anchor(prefix) == key
    }

    private fun load(history: List<UIMessage>, readOnly: Boolean = false): State? {
        if (!loaded) {
            loaded = true
            if (stateFile.isFile) {
                state = runCatching { JsonInstant.decodeFromString<State>(stateFile.readText()) }.getOrNull()
                if (state == null && !readOnly) restore()
            }
        }
        val old = state ?: return null
        if (!matches(old.current.anchor, history)) {
            if (!readOnly) restore()
            return null
        }
        return old
    }

    fun project(history: List<UIMessage>, readOnly: Boolean = false): List<UIMessage> {
        val revision = candidate ?: load(history, readOnly)?.current ?: return history
        if (!matches(revision.anchor, history)) return history
        val key = revision.anchor
        return buildList {
            addAll(revision.messages)
            val growing = history.getOrNull(key.count - 1)
            if (growing?.role == MessageRole.ASSISTANT && growing.parts.size > key.partCount) {
                add(growing.copy(parts = growing.parts.drop(key.partCount)))
            }
            addAll(history.drop(key.count))
        }
    }

    fun summary(history: List<UIMessage>, projected: List<UIMessage> = project(history, readOnly = true)): FreehandMemorySummary {
        val saved = load(history, readOnly = true)
        val current = saved?.current
        return FreehandMemorySummary(current != null, saved?.previous?.let { matches(it.anchor, history) } == true,
            current?.omittedTurnCount ?: 0, current?.customBlockCount ?: 0, current?.attachedImageCount ?: 0,
            projected.map { message ->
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
            })
    }

    fun propose(history: List<UIMessage>, edit: FreehandTranscript.Edit) {
        load(history)
        candidate = FreehandTranscriptRevision(anchor(history), edit.messages,
            edit.omittedTurnCount, edit.customBlockCount, edit.attachedImageCount)
    }

    fun rollback(error: Throwable): Boolean {
        if (candidate == null || !error.isFreehandHistoryError()) return false
        candidate = null
        return true
    }

    fun accept() {
        val pending = candidate ?: return
        save(State(pending, state?.current))
        candidate = null
    }

    fun undo(history: List<UIMessage>) {
        val previous = load(history)?.previous
        check(previous != null && matches(previous.anchor, history)) { "当前分支没有可撤销的整理。" }
        save(State(previous))
        pruneUnusedImages()
    }

    fun restore() {
        candidate = null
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
                it.write(JsonInstant.encodeToString(next).toByteArray())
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
        val retained = listOfNotNull(state?.current, state?.previous).flatMap { revision ->
            revision.messages.flatMap { it.parts.filterIsInstance<UIMessagePart.Image>() }.map { it.url }
        }.toSet()
        for (file in images.listFiles().orEmpty()) {
            if ("file://${file.absolutePath}" !in retained) file.delete()
        }
    }

    fun saveImage(bytes: ByteArray, extension: String): UIMessagePart.Image {
        images.mkdirs()
        val file = File.createTempFile("image-", ".$extension", images)
        file.writeBytes(bytes)
        return UIMessagePart.Image("file://${file.absolutePath}", buildJsonObject { put("freehandImage", true) })
    }

    companion object {
        fun clear(root: File, conversationId: String? = null, workspaceId: String? = null) {
            for (name in listOf("freehand-memory", "freehand-images", "freehand-exchange", "freehand-outputs")) {
                val base = File(root, name)
                if (conversationId == null) {
                    WorkspaceSafeDelete.deleteTreeNoFollow(if (workspaceId == null) base else File(base, workspaceId))
                } else {
                    for (workspace in base.listFiles().orEmpty()) {
                        WorkspaceSafeDelete.deleteTreeNoFollow(File(workspace,
                            if (name == "freehand-memory") "$conversationId.json" else conversationId))
                    }
                }
            }
        }
    }
}

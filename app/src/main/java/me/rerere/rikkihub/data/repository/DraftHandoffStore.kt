package me.rerere.rikkihub.data.repository

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.extractUploadRelativePath
import me.rerere.rikkihub.data.model.localFileUrls
import me.rerere.rikkihub.service.agyFileUrl
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.io.IOException
import kotlin.uuid.Uuid

/** 手机和网页互传的一份草稿。按下「传草稿」时复制出来，传出方自己的草稿不动。 */
@Serializable
data class DraftHandoff(
    val text: String = "",
    val quotes: List<UIMessage.StoppedQuote> = emptyList(),
    /** 新加的附件，传出时各复制一份，两边互不影响。 */
    val attachments: List<UIMessagePart> = emptyList(),
    val edit: Edit? = null,
    val id: Uuid = Uuid.random(),
) {
    /** 正在修改的旧消息。[texts] 是可改的各段正文，[kept] 是还留着的原附件地址，为 null 时没动过原附件。 */
    @Serializable
    data class Edit(val message: Uuid, val texts: List<String>, val kept: List<String>? = null)
}

/** 传出后等另一端来收的草稿。收下或丢弃后就删，不进备份。 */
class DraftHandoffStore(
    context: Context,
    private val filesManager: FilesManager,
    appScope: AppScope,
) {
    enum class Target { PHONE, WEB }

    @Serializable
    private data class Entry(val conversation: Uuid, val target: Target, val sentAt: Long, val draft: DraftHandoff)

    private val directory = context.noBackupFilesDir.resolve(DIRECTORY)
    private val mutex = Mutex()
    private val entries = MutableStateFlow(emptyList<Entry>())
    private val loaded = appScope.async(Dispatchers.IO) {
        entries.value = directory.listFiles().orEmpty().flatMap { it.listFiles().orEmpty().toList() }
            .filter { it.extension == "json" }
            .mapNotNull { file ->
                runCatching { JsonInstant.decodeFromString<Entry>(AtomicFile(file).readFully().decodeToString()) }
                    .onFailure { Log.w("DraftHandoff", "Could not read a draft: ${it.javaClass.simpleName}") }
                    .getOrNull()
            }
            .sortedBy { it.sentAt }
    }

    init {
        appScope.launch {
            loaded.await()
            filesManager.holdDraftAttachments(entries.map { all -> all.flatMap { it.draft.attachments.localFileUrls() } })
        }
    }

    fun pending(conversation: Uuid, target: Target): Flow<List<DraftHandoff>> = entries
        .map { all -> all.filter { it.conversation == conversation && it.target == target }.map { it.draft } }
        .distinctUntilChanged()

    suspend fun list(conversation: Uuid, target: Target): List<DraftHandoff> {
        loaded.await()
        return entries.value.filter { it.conversation == conversation && it.target == target }.map { it.draft }
    }

    val webChanges: Flow<Unit> = entries.map { all -> all.filter { it.target == Target.WEB }.map { it.draft.id } }
        .distinctUntilChanged()
        .map { }

    suspend fun send(conversation: Uuid, target: Target, draft: DraftHandoff) {
        loaded.await()
        val copies = mutableListOf<UIMessagePart>()
        try {
            draft.attachments.mapTo(copies) { copyAttachment(it) }
            val entry = Entry(conversation, target, System.currentTimeMillis(), draft.copy(attachments = copies))
            withContext(Dispatchers.IO) { write(entry) }
            entries.update { it + entry }
        } catch (e: Throwable) {
            filesManager.deleteChatFiles(copies.localFileUrls().map { it.toUri() })
            throw e
        }
    }

    /** 取走一份。几个窗口同时开着时，只有先来的那个拿得到。 */
    suspend fun take(conversation: Uuid, id: Uuid): DraftHandoff? = mutex.withLock {
        loaded.await()
        val entry = entries.value.find { it.conversation == conversation && it.draft.id == id } ?: return null
        withContext(Dispatchers.IO) {
            AtomicFile(file(entry)).delete()
            file(entry).parentFile?.delete()
        }
        // 接手的草稿随后会自己续租，先替它占住附件
        entry.draft.attachments.localFileUrls().mapNotNull(::extractUploadRelativePath)
            .forEach { filesManager.attachmentLeases.track(it) }
        entries.update { it - entry }
        entry.draft
    }

    suspend fun discard(conversation: Uuid, id: Uuid): Boolean {
        val draft = take(conversation, id) ?: return false
        filesManager.deleteChatFiles(draft.attachments.localFileUrls().map { it.toUri() })
        return true
    }

    private fun file(entry: Entry): File = directory.resolve("${entry.conversation}/${entry.draft.id}.json")

    private fun write(entry: Entry) {
        val target = file(entry)
        target.parentFile?.mkdirs()
        val atomic = AtomicFile(target)
        val output = atomic.startWrite()
        try {
            output.write(JsonInstant.encodeToString(entry).encodeToByteArray())
            atomic.finishWrite(output)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
    }

    private suspend fun copyAttachment(part: UIMessagePart): UIMessagePart {
        val url = part.agyFileUrl ?: return part
        if (!url.startsWith("file:")) return part
        val (source, file) = filesManager.resolveUploadRef(url) ?: throw IOException("Attachment is not an upload")
        val copy = filesManager.saveManagedUpload(source.displayName, source.mimeType) { output ->
            file.inputStream().use { it.copyTo(output) }
        }
        val path = filesManager.getFile(copy).toUri().toString()
        val metadata = JsonObject(part.metadata.orEmpty() + ("fileId" to JsonPrimitive(copy.id)))
        return when (part) {
            is UIMessagePart.Image -> part.copy(url = path, metadata = metadata)
            is UIMessagePart.Document -> part.copy(url = path, metadata = metadata)
            is UIMessagePart.Video -> part.copy(url = path, metadata = metadata)
            is UIMessagePart.Audio -> part.copy(url = path, metadata = metadata)
            else -> part
        }
    }

    companion object {
        const val DIRECTORY = "draft-handoffs"
    }
}

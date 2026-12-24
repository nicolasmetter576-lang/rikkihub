package me.rerere.rikkihub.data.board

import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.ImageSend
import me.rerere.rikkihub.service.ChunkCompressionPlanner
import me.rerere.rikkihub.service.CompressRejectedException
import me.rerere.rikkihub.service.estimatedTokens
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import me.rerere.rikkihub.data.db.entity.BoardStewardInboxEntity
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.workspace.resolveSafeLocalFile
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import kotlin.uuid.Uuid

/** Direct uploads outlive the main draft lease and never enter its file list or the CLI upload mount. */
internal class CompanionMaterials(
    private val filesDir: File,
    private val collaborationStatus: CollaborationStatus = CollaborationStatus(null),
) {
    fun directory(conversationId: String) = File(filesDir, "${FileFolders.COMPANION_MATERIALS}/${Uuid.parse(conversationId)}")

    suspend fun copyImages(conversationId: String, id: String, images: List<UIMessagePart.Image>): String =
        withContext(Dispatchers.IO) {
            val uploads = listOf(filesDir.resolve(FileFolders.UPLOAD))
            val folder = directory(conversationId).resolve(id)
            val names = images.mapIndexed { index, image ->
                currentCoroutineContext().ensureActive()
                val original = requireNotNull(resolveSafeLocalFile(image.url, uploads)) { collaborationStatus.imageMissing }
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(original.path, options)
                require(options.outWidth > 0 && options.outHeight > 0 && options.outMimeType?.startsWith("image/") == true) {
                    collaborationStatus.imageRead
                }
                val name = "$index.${options.outMimeType.substringAfter('/')}"
                original.copyTo(folder.resolve(name))
                image.send?.let { folder.resolve("$name.send").writeText(JsonInstant.encodeToString(it)) }
                name
            }
            JsonInstant.encodeToString(names)
        }

    @Serializable
    private data class Progress(
        val recipient: String,
        val revision: String,
        val textOffset: Int = 0,
        val imageIndex: Int = 0,
        val notes: String = "",
    )

    /** Only the private request has a stable position. Main-chat updates can change between attempts. */
    suspend fun prepareTurn(
        original: UIMessage,
        feed: UIMessage?,
        row: BoardStewardInboxEntity?,
        recipient: String,
        budget: Int,
        review: suspend (UIMessage, Int) -> String,
    ): UIMessage? {
        if (feed == null) return prepareLongInput(original, row, recipient, budget, review)
        val target = budget / 4
        val context = if (feed.estimatedTokens() <= target) feed else {
            val last = prepareLongInput(feed, null, recipient, budget, review) ?: return null
            UIMessage.user("主会话更新记录\n" + review(last, target.coerceAtLeast(1)))
        }
        val remaining = budget - context.estimatedTokens()
        val request = prepareLongInput(original, row, recipient, remaining, review) ?: return null
        return request.copy(parts = context.parts + UIMessagePart.Text("\n\n") + request.parts)
    }

    /** Keep the inbox intact until every intermediate request has completed and the last part fits. */
    suspend fun prepareLongInput(
        original: UIMessage,
        row: BoardStewardInboxEntity?,
        recipient: String,
        budget: Int,
        review: suspend (UIMessage, Int) -> String,
    ): UIMessage? {
        if (original.estimatedTokens() <= budget) return original
        if (budget <= 0) return null
        val text = original.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n\n") { it.text }
        val images = original.parts.filterIsInstance<UIMessagePart.Image>()
        val folder = row?.let { directory(it.conversationId).resolve(Uuid.parse(it.id).toString()) }
        val file = folder?.resolve("progress.json")
        val revision = if (row == null) "" else {
            val hash = WorkArchive.fingerprint(text).first
            "utf16-v1:$hash:" + JsonInstant.encodeToString(images.map { it.url })
        }
        var progress = withContext(Dispatchers.IO) {
            file?.takeIf { it.isFile }?.let {
                runCatching { JsonInstant.decodeFromString<Progress>(it.readText()) }.getOrNull()
            }?.takeIf {
                it.recipient == recipient && it.revision == revision &&
                    it.textOffset in 0..text.length && it.imageIndex in 0..images.size &&
                    (it.imageIndex == 0 || it.textOffset == text.length)
            } ?: Progress(recipient, revision)
        }
        val target = (budget / 4).coerceAtLeast(1)
        suspend fun save(offset: Int, index: Int, result: String) {
            progress = Progress(recipient, revision, offset, index, result)
            if (file != null) withContext(Dispatchers.IO) {
                file.parentFile?.mkdirs()
                val temp = File(file.parentFile, "progress.tmp")
                temp.writeText(JsonInstant.encodeToString(progress))
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            }
        }
        fun notes(previous: String) = if (previous.isBlank()) "" else "此前分段的记录（原件仍保留）\n$previous\n\n"
        fun intermediate(previous: String, segment: String, tokens: Int) =
            "当前是同一份资料的一部分。请记录原任务、证据位置、重要原文和未解决的问题，合并此前记录，控制在 $tokens tokens 内。还有后文，暂不执行其他操作。\n\n" +
                notes(previous) + segment
        val planner = ChunkCompressionPlanner(
            listOf(text), target, ::intermediate,
            renderFinal = { previous, segment, tokens ->
                if (images.isNotEmpty()) intermediate(previous, segment, tokens)
                else notes(previous) + "以下是最后一段，请按原任务完成。\n" + segment
            },
            fitsRequest = { UIMessage.user(it).estimatedTokens() <= budget },
        )
        while (progress.textOffset < text.length) {
            currentCoroutineContext().ensureActive()
            val part = try {
                planner.nextSegment(0, progress.textOffset, progress.notes, budget)
            } catch (_: CompressRejectedException) {
                return null
            }
            val input = UIMessage.user(part.prompt)
            if (part.isFinal && images.isEmpty()) return input
            val result = review(input, target)
            val offset = if (part.nextIndex > 0) text.length else part.nextOffset
            save(offset, 0, result)
        }
        while (progress.imageIndex < images.size) {
            val start = progress.imageIndex
            fun page(end: Int): UIMessage {
                val instruction = "第 ${start + 1} 至 $end 张，共 ${images.size} 张。"
                val body = if (end == images.size) notes(progress.notes) + instruction + "请按原任务完成。"
                    else intermediate(progress.notes, instruction, target)
                return UIMessage.user(body).let { it.copy(parts = it.parts + images.subList(start, end)) }
            }
            var end = start
            while (end < images.size && page(end + 1).estimatedTokens() <= budget) end++
            if (end == start) return null
            val input = page(end)
            if (end == images.size) return input
            save(text.length, end, review(input, target))
        }
        return UIMessage.user(notes(progress.notes) + "资料各段均已交付，请按原任务完成。").takeIf { it.estimatedTokens() <= budget }
    }

    fun images(row: BoardStewardInboxEntity): List<UIMessagePart.Image> {
        val encoded = row.images ?: return emptyList()
        val dir = directory(row.conversationId).resolve(Uuid.parse(row.id).toString())
        return JsonInstant.decodeFromString<List<String>>(encoded).map { name ->
            val file = dir.resolve(name)
            val uri = Uri.fromFile(file).toString()
            check(resolveSafeLocalFile(uri, listOf(dir)) != null) { collaborationStatus.imageMissing }
            val send = dir.resolve("$name.send").takeIf(File::isFile)
            UIMessagePart.Image(uri, send = send?.let { JsonInstant.decodeFromString<ImageSend>(it.readText()) })
        }
    }
}

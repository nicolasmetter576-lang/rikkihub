package me.rerere.rikkihub.data.board

import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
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
            var bytes = 0L
            val names = images.mapIndexed { index, image ->
                currentCoroutineContext().ensureActive()
                val original = requireNotNull(resolveSafeLocalFile(image.url, uploads)) { collaborationStatus.imageMissing }
                bytes += original.length()
                require(bytes <= CompanionEngine.MAX_MATERIAL_IMAGE_BYTES) { collaborationStatus.imageLimit }
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(original.path, options)
                require(options.outWidth > 0 && options.outHeight > 0 && options.outMimeType?.startsWith("image/") == true) {
                    collaborationStatus.imageRead
                }
                val name = "$index.${options.outMimeType.substringAfter('/')}"
                original.copyTo(folder.resolve(name))
                name
            }
            JsonInstant.encodeToString(names)
        }

    fun images(row: BoardStewardInboxEntity): List<UIMessagePart.Image> {
        val encoded = row.images ?: return emptyList()
        val dir = directory(row.conversationId).resolve(Uuid.parse(row.id).toString())
        return JsonInstant.decodeFromString<List<String>>(encoded).map { name ->
            val file = dir.resolve(name)
            val uri = Uri.fromFile(file).toString()
            check(resolveSafeLocalFile(uri, listOf(dir)) != null) { collaborationStatus.imageMissing }
            UIMessagePart.Image(uri)
        }
    }
}

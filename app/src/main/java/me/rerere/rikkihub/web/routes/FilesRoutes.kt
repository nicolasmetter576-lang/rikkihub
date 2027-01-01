package me.rerere.rikkihub.web.routes

import android.content.Context
import androidx.core.net.toUri
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.AIAvatar
import me.rerere.ai.util.ImageFacts
import me.rerere.ai.util.imageFacts
import me.rerere.document.LegacyOfficeFormat
import me.rerere.ai.util.ImageOverLimit
import me.rerere.ai.util.ImageSendSetting
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.entity.ManagedFileEntity
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.saveUploadFromBytes
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ForbiddenException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.respondManagedWebFile
import me.rerere.rikkihub.web.resolveManagedWebFile
import me.rerere.rikkihub.web.dto.UploadFilesResponseDto
import me.rerere.rikkihub.web.dto.UploadedFileDto
import me.rerere.rikkihub.web.dto.UploadedImageDto
import java.io.File

fun Route.filesRoutes(
    filesManager: FilesManager,
    context: Context,
    settingsStore: SettingsStore,
) {
    route("/files") {
        // POST /api/files/upload - Upload files
        post("/upload") {
            val multipart = call.receiveMultipart(formFieldLimit = Long.MAX_VALUE)
            val uploadedFiles = mutableListOf<UploadedFileDto>()
            val rejected = mutableListOf<UploadFilesResponseDto.Rejected>()

            while (true) {
                val part = multipart.readPart() ?: break
                try {
                    when (part) {
                        is PartData.FileItem -> {
                            val originalFileName = part.originalFileName
                                ?.takeIf { it.isNotBlank() }
                                ?: "file"
                            val displayName = sanitizeDisplayName(originalFileName)
                            val type = part.contentType?.withoutParameters()?.toString()
                            val entity = if (part.name == "legacyOffice" && type == "application/x-cfb") {
                                val bytes = withContext(Dispatchers.IO) {
                                    part.provider().toInputStream().use { it.readBytes() }
                                }
                                val mime = when (val format = LegacyOfficeFormat.identify(bytes)) {
                                    LegacyOfficeFormat.DOC -> "application/msword"
                                    LegacyOfficeFormat.XLS -> "application/vnd.ms-excel"
                                    else -> {
                                        rejected.add(UploadFilesResponseDto.Rejected(displayName, format.name.lowercase()))
                                        continue
                                    }
                                }
                                filesManager.saveUploadFromBytes(bytes, displayName, mime)
                            } else {
                                val mime = part.contentType?.toString() ?: "application/octet-stream"
                                filesManager.saveManagedUpload(displayName, mime) { out ->
                                    val size = part.provider().toInputStream().use { it.copyTo(out) }
                                    if (size == 0L) throw BadRequestException("Uploaded file is empty")
                                }
                            }
                            uploadedFiles.add(
                                entity.toUploadedFileDto(filesManager, settingsStore.settingsFlow.value.displaySetting.imageSend)
                            )
                        }

                        else -> {
                            // Ignore non-file fields.
                        }
                    }
                } finally {
                    part.dispose()
                }
            }

            if (uploadedFiles.isEmpty() && rejected.isEmpty()) {
                throw BadRequestException("No files uploaded")
            }

            call.respond(
                status = HttpStatusCode.Created,
                message = UploadFilesResponseDto(files = uploadedFiles, rejected = rejected)
            )
        }

        // DELETE /api/files/{id} - Delete managed upload file
        delete("/{id}") {
            val idParam = call.pathParameters["id"]
                ?: throw BadRequestException("Missing file id")
            val id = idParam.toLongOrNull()
                ?: throw BadRequestException("Invalid file id")

            val existing = filesManager.get(id)
                ?: throw NotFoundException("File not found")
            if (AIAvatar.isDedicatedAvatarPrefix(existing.relativePath)) {
                throw ForbiddenException("Dedicated avatar files cannot be deleted via /api/files")
            }

            // Managed-upload only, TOCTOU-safe: the canonical ownership check
            // and the delete run inside one locked critical section
            // (FilesManager.deleteManagedUpload) — a row rewritten between
            // resolve and delete can no longer slip an arbitrary path past it.
            val deleted = filesManager.deleteManagedUpload(id)
            if (!deleted) {
                throw NotFoundException("File not found")
            }

            call.respond(HttpStatusCode.OK, mapOf("status" to "deleted"))
        }

        // GET /api/files/id/{id} - Get managed upload file by ID
        get("/id/{id}") {
            val idParam = call.pathParameters["id"]
                ?: throw BadRequestException("Missing file id")
            val id = idParam.toLongOrNull()
                ?: throw BadRequestException("Invalid file id")

            // Managed-upload only (DB row + canonical subtree check).
            val (entity, file) = filesManager.resolveUploadEntity(id)
                ?: throw NotFoundException("File not found")

            call.respondManagedWebFile(file, entity.mimeType)
        }

        // GET /api/files/path/{...} - Get file by relative path.
        // Admission is restricted to managed resource subtrees
        // (upload/images/fonts + subagent_runs/tool_outputs logs); see
        // WebFileAccessPolicy. Arbitrary filesDir access is denied.
        get("/path/{path...}") {
            val relativePath = call.pathParameters.getAll("path")?.joinToString("/")
                ?: throw BadRequestException("Missing file path")

            val (normalizedPath, file) = withContext(Dispatchers.IO) {
                resolveManagedWebFile(context.filesDir, relativePath)
            }

            // Use managed file MIME type first because on-disk file names are UUID-only.
            val managedFileMime = filesManager.getByRelativePath(normalizedPath)?.mimeType
            call.respondManagedWebFile(file, managedFileMime)
        }
    }
}

// GET /api/assets/{...} - Get file from app assets
fun Route.assetsRoutes(context: Context) {
    route("/assets") {
        get("/{path...}") {
            val relativePath = call.pathParameters.getAll("path")?.joinToString("/")
                ?: throw BadRequestException("Missing asset path")

            if (relativePath.contains("..") || relativePath.startsWith("/")) {
                throw BadRequestException("Invalid asset path")
            }

            val contentType = when (relativePath.substringAfterLast('.').lowercase()) {
                "jpg", "jpeg" -> ContentType.Image.JPEG
                "png" -> ContentType.Image.PNG
                "gif" -> ContentType.Image.GIF
                "webp" -> ContentType("image", "webp")
                "svg" -> ContentType.Image.SVG
                "json" -> ContentType.Application.Json
                "html" -> ContentType.Text.Html
                "txt" -> ContentType.Text.Plain
                else -> ContentType.Application.OctetStream
            }

            val inputStream = try {
                withContext(Dispatchers.IO) { context.assets.open(relativePath) }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                throw NotFoundException("Asset not found: $relativePath")
            }
            call.response.header("Content-Type", contentType.toString())
            try {
                call.respondOutputStream(contentType) {
                    withContext(Dispatchers.IO) {
                        inputStream.use { it.copyTo(this@respondOutputStream) }
                    }
                }
            } catch (t: Throwable) {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    runCatching { inputStream.close() }
                }
                throw t
            }
        }
    }
}

private val CONTROL_CHAR_REGEX = Regex("[\\u0000-\\u001F\\u007F]")

private fun sanitizeDisplayName(fileName: String): String {
    val normalized = fileName.substringAfterLast('/').substringAfterLast('\\')
    return normalized
        .replace(CONTROL_CHAR_REGEX, "")
        .ifBlank { "file" }
}

internal suspend fun ManagedFileEntity.toUploadedFileDto(
    filesManager: FilesManager,
    imageSend: ImageSendSetting,
): UploadedFileDto {
    val file = filesManager.getFile(this)
    return UploadedFileDto(
        id = id,
        url = file.toUri().toString(),
        fileName = displayName,
        mime = mimeType,
        size = sizeBytes,
        image = if (mimeType.startsWith("image/") && !mimeType.startsWith("image/svg")) file.uploadedImage(imageSend) else null,
    )
}

/** 损坏或读不出的图片返回 null，不影响上传。 */
private suspend fun File.uploadedImage(setting: ImageSendSetting): UploadedImageDto? = withContext(Dispatchers.IO) {
    runCatching {
        if (imageFacts() == null) return@runCatching null
        val before = setting.overLimit(this@uploadedImage)
        val asking = before != null && setting.overLimit == ImageOverLimit.ASK
        UploadedImageDto(
            send = when {
                asking -> null
                before != null && setting.overLimit == ImageOverLimit.COMPRESS -> setting.compressed
                else -> setting.original
            },
            original = setting.original,
            compressed = setting.compressed,
            before = before?.toDto(),
            after = if (asking) checkNotNull(imageFacts(setting.compressed)).toDto() else null,
        )
    }.getOrNull()
}

private fun ImageFacts.toDto() = UploadedImageDto.Facts(width, height, bytes)

package me.rerere.rikkihub.desktop.web

import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.jvm.javaio.toInputStream
import me.rerere.rikkihub.desktop.storage.DesktopDeleteFileResult
import me.rerere.rikkihub.desktop.storage.DesktopFileStore
import me.rerere.rikkihub.desktop.storage.DesktopSettingsStore
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.NotFoundException

private const val MAX_LEASE_URLS = 500

fun Route.desktopFileRoutes(
    fileStore: DesktopFileStore,
    settingsStore: DesktopSettingsStore,
) {
    route("/files") {
        // POST /api/files/upload
        post("/upload") {
            val multipart = call.receiveMultipart(formFieldLimit = Long.MAX_VALUE)
            val uploadedFiles = mutableListOf<DesktopUploadedFileDto>()
            val rejected = mutableListOf<DesktopUploadFilesResponseDto.Rejected>()
            val imageSend = settingsStore.current.displaySetting.imageSend

            while (true) {
                val part = multipart.readPart() ?: break
                try {
                    if (part is PartData.FileItem) {
                        val originalName = part.originalFileName?.takeIf { it.isNotBlank() } ?: "file"
                        val mime = part.contentType?.toString()?.takeIf { it.isNotBlank() }
                            ?: guessDesktopFileMime(originalName)
                        val uploaded = fileStore.saveUpload(
                            displayName = originalName,
                            mimeType = mime,
                            imageSend = imageSend,
                        ) { out ->
                            part.provider().toInputStream().use { input ->
                                input.copyTo(out)
                            }
                        }
                        uploadedFiles.add(
                            DesktopUploadedFileDto(
                                id = uploaded.entity.id,
                                url = "/api/files/id/${uploaded.entity.id}",
                                fileName = uploaded.entity.displayName,
                                mime = uploaded.entity.mimeType,
                                size = uploaded.entity.sizeBytes,
                                image = uploaded.image?.toDto(),
                            ),
                        )
                    }
                } finally {
                    part.release()
                }
            }

            if (uploadedFiles.isEmpty() && rejected.isEmpty()) {
                throw BadRequestException("No files uploaded")
            }

            call.respond(
                HttpStatusCode.Created,
                DesktopUploadFilesResponseDto(files = uploadedFiles, rejected = rejected),
            )
        }

        // GET /api/files/id/{id}
        get("/id/{id}") {
            val id = call.pathParameters["id"]?.toLongOrNull()
                ?: throw BadRequestException("Invalid file id")
            val (entity, file) = fileStore.resolveById(id)
                ?: throw NotFoundException("File not found")
            call.respondDesktopManagedFile(file, entity.mimeType)
        }

        // GET /api/files/path/{path...}
        get("/path/{path...}") {
            val relativePath = call.pathParameters.getAll("path")?.joinToString("/")
                ?: throw BadRequestException("Missing file path")
            val (entity, file) = fileStore.resolveByRelativePath(relativePath)
            call.respondDesktopManagedFile(file, entity?.mimeType)
        }

        // DELETE /api/files/{id}
        delete("/{id}") {
            val id = call.pathParameters["id"]?.toLongOrNull()
                ?: throw BadRequestException("Invalid file id")
            when (fileStore.deleteFile(id)) {
                DesktopDeleteFileResult.NotFound -> throw NotFoundException("File not found")
                is DesktopDeleteFileResult.Deleted,
                is DesktopDeleteFileResult.DeferredRetention,
                -> call.respond(HttpStatusCode.OK, mapOf("status" to "deleted"))
            }
        }
    }

    route("/storage") {
        // POST /api/storage/leases
        post("/leases") {
            val request = call.receive<DesktopStorageLeaseRenewRequest>()
            if (request.urls.size > MAX_LEASE_URLS) {
                throw BadRequestException("Too many urls: max $MAX_LEASE_URLS")
            }
            if (request.urls.isEmpty() && request.owner == null) {
                throw BadRequestException("urls must not be empty")
            }
            val owner = request.owner?.trim()?.takeIf { it.isNotEmpty() } ?: "desktop"
            val result = fileStore.renewLeases(urls = request.urls, owner = owner)
            call.respond(
                HttpStatusCode.OK,
                DesktopStorageLeaseRenewResponse(
                    renewed = result.renewedIds.size,
                    rejected = result.rejected,
                    leaseTtlMillis = result.leaseTtlMillis,
                ),
            )
        }
    }
}

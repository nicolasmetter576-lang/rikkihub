package me.rerere.rikkihub.desktop.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import me.rerere.rikkihub.desktop.chat.DesktopChatCoordinator
import me.rerere.rikkihub.desktop.storage.DesktopConversationStore
import me.rerere.rikkihub.desktop.storage.DesktopSettingsStore
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ConflictException

fun Route.desktopFolderRoutes(
    conversationStore: DesktopConversationStore,
    settingsStore: DesktopSettingsStore,
    coordinator: DesktopChatCoordinator,
) {
    route("/folders") {
        get {
            val assistantId = call.request.queryParameters["assistantId"]
                ?.takeIf { it.isNotBlank() }
                ?.toDesktopUuid("assistantId")
                ?: settingsStore.current.assistantId
            val folders = conversationStore.listFolders(assistantId)
            call.respond(HttpStatusCode.OK, folders.map { it.toDto() })
        }

        post {
            val request = call.receive<DesktopCreateFolderRequest>()
            val name = request.name.trim()
            if (name.isEmpty()) throw BadRequestException("Folder name must not be blank")
            val folder = conversationStore.createFolder(settingsStore.current.assistantId, name)
            call.respond(HttpStatusCode.Created, folder.toDto())
        }

        post("/{id}/rename") {
            val folderId = call.parameters["id"].toDesktopUuid("folder id")
            val request = call.receive<DesktopRenameFolderRequest>()
            val name = request.name.trim()
            if (name.isEmpty()) throw BadRequestException("Folder name must not be blank")
            conversationStore.renameFolder(folderId, name)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        delete("/{id}") {
            val folderId = call.parameters["id"].toDesktopUuid("folder id")
            if (coordinator.hasGeneratingConversationInFolder(folderId)) {
                throw ConflictException("Folder has a generating conversation")
            }
            conversationStore.deleteFolder(folderId)
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

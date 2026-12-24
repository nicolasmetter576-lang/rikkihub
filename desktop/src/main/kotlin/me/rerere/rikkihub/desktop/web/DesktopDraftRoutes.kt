package me.rerere.rikkihub.desktop.web

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import me.rerere.rikkihub.desktop.storage.DesktopDraftStore
import me.rerere.rikkihub.web.BadRequestException

fun Route.desktopDraftRoutes(
    draftStore: DesktopDraftStore,
) {
    route("/desktop/drafts") {
        get {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(HttpStatusCode.OK, draftStore.loadAll())
        }

        put {
            val batch = call.receive<DesktopDraftBatchRequestDto>()
            try {
                draftStore.batchSync(batch.upserts, batch.deletes)
            } catch (e: IllegalArgumentException) {
                throw BadRequestException(e.message ?: "Invalid draft payload")
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        delete("/{scope}/{key...}") {
            val scope = call.parameters["scope"].orEmpty()
            val key = call.parameters.getAll("key")?.joinToString("/").orEmpty()
            try {
                draftStore.delete(scope, key)
            } catch (e: IllegalArgumentException) {
                throw BadRequestException(e.message ?: "Invalid draft scope or key")
            }
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

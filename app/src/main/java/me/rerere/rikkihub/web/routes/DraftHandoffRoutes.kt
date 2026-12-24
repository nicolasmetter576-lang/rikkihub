package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.DraftHandoff
import me.rerere.rikkihub.data.repository.DraftHandoffStore
import me.rerere.rikkihub.data.repository.DraftHandoffStore.Target
import me.rerere.rikkihub.web.NotFoundException
import kotlin.uuid.Uuid

/** 手机和网页互传草稿。GET 是等网页来收的，POST 传给手机，DELETE 收下或丢弃。 */
internal fun Route.draftHandoffRoutes(store: DraftHandoffStore, conversationRepo: ConversationRepository) {
    route("/conversations/{id}/draft-handoffs") {
        get {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(store.list(call.parameters["id"].toUuid("conversation id"), Target.WEB))
        }
        post {
            val id = call.parameters["id"].toUuid("conversation id")
            if (!conversationRepo.existsConversationById(id)) throw NotFoundException("Conversation not found")
            store.send(id, Target.PHONE, call.receive<DraftHandoff>().copy(id = Uuid.random()))
            call.respond(HttpStatusCode.Created)
        }
        delete("/{handoff}") {
            val id = call.parameters["id"].toUuid("conversation id")
            val handoff = call.parameters["handoff"].toUuid("draft id")
            val found = if (call.request.queryParameters["discard"] == "true") store.discard(id, handoff)
                else store.take(id, handoff) != null
            if (!found) throw NotFoundException("Draft already received")
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

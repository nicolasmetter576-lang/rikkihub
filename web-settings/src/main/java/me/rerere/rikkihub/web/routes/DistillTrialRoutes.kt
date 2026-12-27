package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillTrialService
import me.rerere.rikkihub.data.distill.TrialFailure
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.CodedApiException

internal fun Route.distillTrialRoutes(service: DistillTrialService) {
    get("/trials/library/{styleId}") {
        call.respondTrial { service.library(call.parameters["styleId"]!!) }
    }
    get("/trials/{groupId}") {
        call.respondTrial { service.group(call.parameters["groupId"]!!) }
    }
    get("/trial-pieces/{pieceId}") {
        call.respondTrial { service.piece(call.parameters["pieceId"]!!) }
    }
    post("/trial-tasks") {
        call.respondTrial { service.saveTask(call.receive()) }
    }
    post("/trial-tasks/{id}/reset") {
        val revision = call.request.queryParameters["revision"]?.toLongOrNull()
            ?: throw BadRequestException("Missing task revision")
        call.respondTrial { service.resetTask(call.parameters["id"]!!, revision) }
    }
    post("/trials/samples") {
        call.respondTrial { service.saveSample(call.receive()) }
    }
    post("/trials/samples/swap") {
        call.respondTrial { service.swapSamples(call.receive()) }
    }
    post("/trials/preview") {
        call.respondTrial { service.preview(call.receive()) }
    }
    post("/trials") {
        call.respondTrial { service.start(call.receive()) }
    }
    post("/trials/rounds") {
        call.respondTrial { service.next(call.receive()) }
    }
    post("/trials/{groupId}/rounds/{roundId}/candidate") {
        call.respondTrial { service.snapshotCandidate(call.parameters["groupId"]!!, call.parameters["roundId"]!!) }
    }
    post("/trials/{groupId}/stop") {
        call.respondTrial { service.stop(call.parameters["groupId"]!!) }
    }
    post("/trial-pieces/notes") {
        call.respondTrial { service.saveNotes(call.receive()) }
    }
    post("/trials/questions") {
        call.respondTrial { service.generate(call.receive()) }
    }
}

private suspend inline fun <reified T : Any> ApplicationCall.respondTrial(block: () -> T) {
    val response = try {
        block()
    } catch (failure: TrialFailure) {
        val status = when (failure.code) {
            "trial_not_found", "trial_round_missing", "trial_version_missing", "trial_candidate_missing",
            DistillErrorCodes.STYLE_NOT_FOUND -> HttpStatusCode.NotFound
            "trial_revision_conflict", "trial_busy", "trial_preview_expired", "trial_model_changed",
            "trial_note_mismatch", "trial_candidate_mismatch", DistillErrorCodes.OPERATION_CONFLICT,
            DistillErrorCodes.RESTORE_GENERATION_CHANGED, DistillErrorCodes.UNCONFIRMED_RESULT -> HttpStatusCode.Conflict
            else -> HttpStatusCode.BadRequest
        }
        throw CodedApiException(status, failure.code, failure.code)
    }
    respond(HttpStatusCode.OK, response)
}

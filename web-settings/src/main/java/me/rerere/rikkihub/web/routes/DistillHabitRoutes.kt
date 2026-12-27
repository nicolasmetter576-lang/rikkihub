package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.distill.DistillConfig
import me.rerere.rikkihub.data.distill.DistillHabitGenerateRequest
import me.rerere.rikkihub.data.distill.DistillHabitProfile
import me.rerere.rikkihub.data.distill.DistillHabitRunState
import me.rerere.rikkihub.data.distill.DistillHabitService
import me.rerere.rikkihub.data.distill.DistillHabitSnapshot
import me.rerere.rikkihub.data.distill.DistillHabitStartResult
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.web.BadRequestException

@Serializable
private data class DistillHabitConfigUpdateWebRequest(
    val enabled: Boolean? = null,
    val updateActiveProfileKey: Boolean = false,
    val activeProfileKey: String? = null,
    val updateSelectedWritingModel: Boolean = false,
    val selectedWritingModel: DistillModelSelection? = null,
    val samplesPerPrompt: Int? = null,
)

@Serializable
private data class DistillHabitDeleteProfileWebRequest(
    val profileKey: String,
)

@Serializable
private data class DistillHabitConfigActionWebResponse(
    val config: DistillConfig,
    val snapshot: DistillHabitSnapshot,
)

@Serializable
private data class DistillHabitGenerateWebResponse(
    val started: Boolean = false,
    val reused: Boolean = false,
    val run: DistillHabitRunState? = null,
    val profile: DistillHabitProfile? = null,
    val config: DistillConfig? = null,
    val snapshot: DistillHabitSnapshot,
)

@Serializable
private data class DistillHabitRejectedWebResponse(
    val error: String,
    val code: Int,
    val errorCode: String,
    val selectionSnapshot: DistillModelSelection? = null,
)

internal fun Route.distillHabitRoutes(habitService: DistillHabitService) {
    route("/habit-reference") {
        get {
            call.respond(HttpStatusCode.OK, habitService.getSnapshot())
        }

        post("/config") {
            val request = call.receive<DistillHabitConfigUpdateWebRequest>()
            val config = habitService.updateConfig(
                enabled = request.enabled,
                updateActiveProfileKey = request.updateActiveProfileKey,
                activeProfileKey = request.activeProfileKey,
                updateSelectedWritingModel = request.updateSelectedWritingModel,
                selectedWritingModel = request.selectedWritingModel,
                samplesPerPrompt = request.samplesPerPrompt,
            )
            call.respond(
                HttpStatusCode.OK,
                DistillHabitConfigActionWebResponse(
                    config = config,
                    snapshot = habitService.getSnapshot(),
                ),
            )
        }

        post("/generate") {
            val request = call.receive<DistillHabitGenerateRequest>()
            when (val result = habitService.startGeneration(request)) {
                is DistillHabitStartResult.Started -> {
                    call.respond(
                        HttpStatusCode.Accepted,
                        DistillHabitGenerateWebResponse(
                            started = true,
                            reused = false,
                            run = result.run,
                            snapshot = result.snapshot,
                        ),
                    )
                }
                is DistillHabitStartResult.Reused -> {
                    call.respond(
                        HttpStatusCode.OK,
                        DistillHabitGenerateWebResponse(
                            started = false,
                            reused = true,
                            profile = result.profile,
                            config = result.config,
                            snapshot = result.snapshot,
                        ),
                    )
                }
                is DistillHabitStartResult.Rejected -> {
                    val status = if (result.errorCode == DistillHabitService.ERROR_ALREADY_ACTIVE) {
                        HttpStatusCode.Conflict
                    } else {
                        HttpStatusCode.BadRequest
                    }
                    call.respond(
                        status,
                        DistillHabitRejectedWebResponse(
                            error = "Cannot start model habit reference generation",
                            code = status.value,
                            errorCode = result.errorCode,
                            selectionSnapshot = result.selectionSnapshot,
                        ),
                    )
                }
            }
        }

        post("/stop") {
            call.respond(HttpStatusCode.OK, habitService.stopGeneration())
        }

        post("/profiles/delete") {
            val request = call.receive<DistillHabitDeleteProfileWebRequest>()
            if (request.profileKey.isBlank()) {
                throw BadRequestException("Missing profileKey")
            }
            val config = habitService.deleteProfile(request.profileKey)
            call.respond(
                HttpStatusCode.OK,
                DistillHabitConfigActionWebResponse(
                    config = config,
                    snapshot = habitService.getSnapshot(),
                ),
            )
        }
    }
}

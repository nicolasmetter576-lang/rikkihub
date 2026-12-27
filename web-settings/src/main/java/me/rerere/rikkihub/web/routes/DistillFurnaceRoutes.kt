package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillFurnace
import me.rerere.rikkihub.data.distill.DistillFurnaceFailure
import me.rerere.rikkihub.data.distill.DistillFurnaceRecipe
import me.rerere.rikkihub.data.distill.DistillFurnaceRetry
import me.rerere.rikkihub.data.distill.DistillFurnaceService
import me.rerere.rikkihub.web.CodedApiException

internal fun Route.distillFurnaceRoutes(service: DistillFurnaceService) {
    furnaceRoutes(service)
    furnaceRunRoutes(service)
    recipeRoutes(service)
}

private fun Route.furnaceRoutes(service: DistillFurnaceService) {
    get("/furnaces") {
        call.respondFurnace { service.listFurnaces() }
    }
    get("/furnaces/current") {
        call.respondFurnace { CurrentFurnaceResponse(service.currentFurnace()) }
    }
    get("/furnaces/{id}") {
        call.respondFurnace { service.getFurnace(call.id) }
    }
    post("/furnaces/items") {
        call.respondFurnace { service.addItems(call.receive()) }
    }
    post("/furnaces/{id}/items/remove") {
        val request = call.receive<RemoveItemsRequest>()
        call.respondFurnace { service.removeItems(call.id, request.itemIds) }
    }
    post("/furnaces/{id}") {
        val request = call.receive<SaveFurnaceRequest>()
        call.respondFurnace { service.saveFurnace(call.id, request.baseRevision, request.recipe) }
    }
    post("/furnaces/{id}/follow") {
        val request = call.receive<FollowRequest>()
        call.respondFurnace { service.setFollow(call.id, request.baseRevision, request.itemId, request.follow) }
    }
    post("/furnaces/{id}/template") {
        val request = call.receive<TemplateRequest>()
        call.respondFurnace { service.setTemplate(call.id, request.baseRevision, request.templateId) }
    }
    post("/furnaces/{id}/discard") {
        call.respondFurnace { ChangedResponse(service.discardFurnace(call.id)) }
    }
    post("/furnaces/{id}/restore") {
        call.respondFurnace { service.restoreFurnace(call.id) }
    }
    get("/furnaces/{id}/preview") {
        call.respondFurnace { service.preview(call.id) }
    }
    post("/furnaces/{id}/lock-output") {
        val request = call.receive<LockOutputRequest>()
        call.respondFurnace { service.lockOutput(call.id, request.baseRevision, request.runId, request.targetId) }
    }
    post("/furnaces/{id}/load-run") {
        val request = call.receive<LoadRunRequest>()
        call.respondFurnace { service.loadRun(call.id, request.baseRevision, request.runId) }
    }
}

private fun Route.furnaceRunRoutes(service: DistillFurnaceService) {
    post("/furnace-runs") {
        call.respondFurnace { service.start(call.receive()) }
    }
    get("/furnace-runs/{id}") {
        call.respondFurnace { service.getRun(call.id) }
    }
    post("/furnace-runs/{id}/stop") {
        call.respondFurnace { service.stop(call.id) }
    }
    post("/furnace-runs/{id}/retry") {
        val request = call.receive<RetryRequest>()
        call.respondFurnace {
            service.retry(DistillFurnaceRetry(call.id, request.groupIds, request.confirmResend, request.streamOverride))
        }
    }
    post("/furnace-runs/{id}/conflict") {
        val request = call.receive<ConflictRequest>()
        call.respondFurnace { service.resolveConflict(call.id, request.targetId, request.keepLockId, request.keepAll) }
    }
    post("/furnace-runs/{id}/apply") {
        val request = call.receive<ApplyRequest>()
        call.respondFurnace { service.applyOutput(call.id, request.targetId, request.text, request.expectedCurrent) }
    }
    post("/furnace-runs/{id}/file") {
        val request = call.receive<FileRunRequest>()
        call.respondFurnace { service.fileRun(call.id, request.name) }
    }
    post("/furnace-runs/{id}/discard") {
        call.respondFurnace { ChangedResponse(service.discardRun(call.id)) }
    }
    post("/furnace-runs/{id}/restore") {
        call.respondFurnace { service.restoreRun(call.id) }
    }
}

private fun Route.recipeRoutes(service: DistillFurnaceService) {
    get("/recipes") {
        call.respondFurnace { service.listRecipes() }
    }
    get("/recipes/{id}") {
        call.respondFurnace { service.getRecipe(call.id) }
    }
    post("/recipes") {
        call.respondFurnace { service.saveRecipe(call.receive()) }
    }
    post("/recipes/{id}/rename") {
        val request = call.receive<RenameRequest>()
        call.respondFurnace { service.renameRecipe(call.id, request.baseRevision, request.name) }
    }
    post("/recipes/{id}/duplicate") {
        val request = call.receive<DuplicateRequest>()
        call.respondFurnace { service.duplicateRecipe(call.id, request.name, request.operationId) }
    }
    post("/recipes/{id}/delete") {
        call.respondFurnace { ChangedResponse(service.deleteRecipe(call.id)) }
    }
    post("/recipes/{id}/restore") {
        call.respondFurnace { service.restoreRecipe(call.id) }
    }
    post("/recipes/{id}/load") {
        call.respondFurnace { service.loadRecipe(call.id) }
    }
}

@Serializable
private data class CurrentFurnaceResponse(val furnace: DistillFurnace?)

@Serializable
private data class ChangedResponse(val changed: Boolean)

@Serializable
private data class RemoveItemsRequest(val itemIds: List<String>)

@Serializable
private data class SaveFurnaceRequest(val baseRevision: Long, val recipe: DistillFurnaceRecipe)

@Serializable
private data class FollowRequest(val baseRevision: Long, val itemId: String, val follow: Boolean)

@Serializable
private data class TemplateRequest(val baseRevision: Long, val templateId: String)

@Serializable
private data class LockOutputRequest(val baseRevision: Long, val runId: String, val targetId: String)

@Serializable
private data class LoadRunRequest(val baseRevision: Long, val runId: String)

@Serializable
private data class RetryRequest(
    val groupIds: List<String>? = null,
    val confirmResend: Boolean = false,
    val streamOverride: Boolean? = null,
)

@Serializable
private data class ConflictRequest(val targetId: String, val keepLockId: String? = null, val keepAll: Boolean = false)

@Serializable
private data class ApplyRequest(val targetId: String, val text: String, val expectedCurrent: String)

@Serializable
private data class FileRunRequest(val name: String)

@Serializable
private data class RenameRequest(val baseRevision: Long, val name: String)

@Serializable
private data class DuplicateRequest(val name: String, val operationId: String)

private val ApplicationCall.id: String get() = parameters["id"]!!

private suspend inline fun <reified T : Any> ApplicationCall.respondFurnace(block: () -> T) {
    val response = try {
        block()
    } catch (failure: DistillFurnaceFailure) {
        val status = when (failure.code) {
            "furnace_not_found", "run_not_found", "recipe_not_found", DistillErrorCodes.STYLE_NOT_FOUND ->
                HttpStatusCode.NotFound
            "furnace_revision_conflict", "recipe_revision_conflict", "furnace_busy", "excerpt_changed",
            "run_not_retryable", DistillErrorCodes.STYLE_REVISION_CONFLICT, DistillErrorCodes.OPERATION_CONFLICT,
            DistillErrorCodes.RESTORE_GENERATION_CHANGED, DistillErrorCodes.UNCONFIRMED_RESULT -> HttpStatusCode.Conflict
            else -> HttpStatusCode.BadRequest
        }
        throw CodedApiException(status, failure.code, failure.code)
    }
    respond(HttpStatusCode.OK, response)
}

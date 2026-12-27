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
import me.rerere.rikkihub.data.distill.DistillFurnaceFailure
import me.rerere.rikkihub.data.distill.DistillFurnaceService
import me.rerere.rikkihub.data.distill.DistillRecipeFile
import me.rerere.rikkihub.data.distill.DistillRecipeFiles
import me.rerere.rikkihub.data.distill.DistillSplitFailure
import me.rerere.rikkihub.data.distill.DistillSplitRequest
import me.rerere.rikkihub.data.distill.DistillStyleFiles
import me.rerere.rikkihub.data.distill.DistillTemplateFiles
import me.rerere.rikkihub.data.distill.DistillTextSplitService
import me.rerere.rikkihub.web.CodedApiException

@Serializable
private data class RecipeFilePreviewInput(val text: String)

@Serializable
private data class RecipeFileImportInput(
    val operationId: String,
    val document: DistillRecipeFile,
)

internal fun Route.distillExchangeRoutes(
    furnace: DistillFurnaceService,
    split: DistillTextSplitService,
) {
    val recipeFiles = DistillRecipeFiles(furnace)

    get("/recipes/{id}/file") {
        val id = call.parameters["id"].orEmpty()
        call.respondRecipeFile { recipeFiles.export(id) }
    }

    post("/recipe-files/preview") {
        val input = call.receive<RecipeFilePreviewInput>()
        call.respondRecipeFile { DistillRecipeFiles.preview(input.text) }
    }

    post("/recipe-files/import") {
        val input = call.receive<RecipeFileImportInput>()
        call.respondRecipeFile { recipeFiles.importFile(input.operationId, input.document) }
    }

    post("/splits") {
        val request = call.receive<DistillSplitRequest>()
        call.respondSplit { split.start(request) }
    }

    get("/splits/{id}") {
        val id = call.parameters["id"].orEmpty()
        val state = split.get(id)
            ?: throw CodedApiException(HttpStatusCode.NotFound, "split_not_found", "split_not_found")
        call.respond(HttpStatusCode.OK, state)
    }

    post("/splits/{id}/stop") {
        val id = call.parameters["id"].orEmpty()
        val state = split.stop(id)
            ?: throw CodedApiException(HttpStatusCode.NotFound, "split_not_found", "split_not_found")
        call.respond(HttpStatusCode.OK, state)
    }
}

private suspend inline fun <reified T : Any> ApplicationCall.respondRecipeFile(block: () -> T) {
    val result = try {
        block()
    } catch (wrong: DistillRecipeFiles.WrongFileType) {
        val code = when (wrong.detectedFormat) {
            DistillStyleFiles.FORMAT -> "recipe_file_is_style"
            DistillTemplateFiles.FORMAT -> "recipe_file_is_template"
            else -> "recipe_file_invalid"
        }
        throw CodedApiException(HttpStatusCode.BadRequest, code, code)
    } catch (_: DistillRecipeFiles.NewerVersion) {
        throw CodedApiException(HttpStatusCode.BadRequest, "recipe_file_newer", "recipe_file_newer")
    } catch (failure: DistillFurnaceFailure) {
        val status = when (failure.code) {
            "recipe_not_found", "furnace_not_found", DistillErrorCodes.STYLE_NOT_FOUND -> HttpStatusCode.NotFound
            "recipe_revision_conflict", "furnace_revision_conflict", "furnace_busy",
            DistillErrorCodes.OPERATION_CONFLICT, DistillErrorCodes.RESTORE_GENERATION_CHANGED,
            -> HttpStatusCode.Conflict
            else -> HttpStatusCode.BadRequest
        }
        throw CodedApiException(status, failure.code, failure.code)
    } catch (_: IllegalArgumentException) {
        throw CodedApiException(HttpStatusCode.BadRequest, "recipe_file_invalid", "recipe_file_invalid")
    }
    respond(HttpStatusCode.OK, result)
}

private suspend inline fun <reified T : Any> ApplicationCall.respondSplit(block: () -> T) {
    val result = try {
        block()
    } catch (failure: DistillSplitFailure) {
        val status = when (failure.code) {
            "split_not_found" -> HttpStatusCode.NotFound
            DistillErrorCodes.OPERATION_CONFLICT, DistillErrorCodes.RESTORE_GENERATION_CHANGED -> HttpStatusCode.Conflict
            else -> HttpStatusCode.BadRequest
        }
        throw CodedApiException(status, failure.code, failure.code)
    } catch (_: IllegalArgumentException) {
        throw CodedApiException(HttpStatusCode.BadRequest, "split_invalid", "split_invalid")
    }
    respond(HttpStatusCode.OK, result)
}

package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.distill.DistillStyleFiles
import me.rerere.rikkihub.data.distill.DistillStyleImport
import me.rerere.rikkihub.web.CodedApiException

@Serializable
private data class StyleFileInput(val fileName: String, val text: String, val unassigned: String)

internal fun Route.distillStyleFileRoutes(services: WebDistillServices) {
    val files = DistillStyleFiles(services.repository, services.coverStore) { styleId ->
        services.trialService?.library(styleId)?.samples?.filterNot { it.deleted }.orEmpty()
    }
    get("/styles/{id}/file") {
        val query = call.request.queryParameters
        val styleId = call.parameters["id"].orEmpty()
        val includeSamples = query["includeSamples"] == "true"
        val sampleIds = if (query.contains("sampleIds")) {
            query.getAll("sampleIds")
                .orEmpty()
                .flatMap { it.split(',') }
                .map(String::trim)
                .filter(String::isNotEmpty)
                .toSet()
        } else {
            null
        }
        call.respond(
            styleFileAction {
                files.export(
                    styleId = styleId,
                    complete = query["format"] == "complete",
                    blockId = query["blockId"],
                    includeSamples = includeSamples,
                    sampleIds = sampleIds,
                )
            },
        )
    }
    post("/files/preview") {
        val input = call.receive<StyleFileInput>()
        call.respond(styleFileAction { DistillStyleFiles.preview(input.fileName, input.text, input.unassigned) })
    }
    post("/files/import") {
        val request = call.receive<DistillStyleImport>()
        val styleId = styleFileAction { files.apply(request) }
        call.respond(mapOf("styleId" to styleId))
    }
}

private inline fun <T> styleFileAction(block: () -> T): T = try {
    block()
} catch (_: DistillStyleFiles.WrongFileType) {
    throw CodedApiException(HttpStatusCode.BadRequest, "style_file_is_template", "Selected file is a template file")
} catch (_: DistillStyleFiles.NewerVersion) {
    throw CodedApiException(HttpStatusCode.BadRequest, "style_file_newer", "Unsupported style file version")
} catch (_: DistillStyleFiles.EmptyExport) {
    throw CodedApiException(HttpStatusCode.BadRequest, "style_file_empty", "No text selected for export")
} catch (_: DistillStyleFiles.StaleStyle) {
    throw CodedApiException(HttpStatusCode.Conflict, "style_file_stale", "Style changed or deleted")
} catch (_: IllegalArgumentException) {
    throw CodedApiException(HttpStatusCode.BadRequest, "style_file_invalid", "Invalid style file")
}

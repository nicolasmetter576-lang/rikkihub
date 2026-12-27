package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTemplateFiles
import me.rerere.rikkihub.data.distill.DistillTemplateImport
import me.rerere.rikkihub.web.CodedApiException

@Serializable
private data class TemplateFileInput(val fileName: String = "", val text: String)

@Serializable
private data class TemplateImportResponse(val template: DistillTemplate)

internal fun Route.distillTemplateFileRoutes(services: WebDistillServices) {
    val files = DistillTemplateFiles(services.repository, services.templateLoader)
    get("/templates/{id}/file") {
        val templateId = call.parameters["id"].orEmpty()
        call.respond(templateFileAction { files.export(templateId) })
    }
    post("/templates/file/preview") {
        val input = call.receive<TemplateFileInput>()
        call.respond(templateFileAction { DistillTemplateFiles.preview(input.text) })
    }
    post("/templates/file/import") {
        val request = call.receive<DistillTemplateImport>()
        val template = templateFileAction { files.apply(request) }
        call.respond(TemplateImportResponse(template = template))
    }
}

private inline fun <T> templateFileAction(block: () -> T): T = try {
    block()
} catch (_: DistillTemplateFiles.WrongFileType) {
    throw CodedApiException(HttpStatusCode.BadRequest, "template_file_is_style", "Selected file is a style file")
} catch (_: DistillTemplateFiles.NewerVersion) {
    throw CodedApiException(HttpStatusCode.BadRequest, "template_file_newer", "Unsupported template file version")
} catch (_: DistillTemplateFiles.NotFound) {
    throw CodedApiException(HttpStatusCode.NotFound, "template_file_not_found", "Template not found")
} catch (_: IllegalArgumentException) {
    throw CodedApiException(HttpStatusCode.BadRequest, "template_file_invalid", "Invalid template file")
}

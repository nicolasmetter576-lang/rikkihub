package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.distill.DistillAdjustmentControlResult
import me.rerere.rikkihub.data.distill.DistillAdjustmentErrorCodes
import me.rerere.rikkihub.data.distill.DistillAdjustmentService
import me.rerere.rikkihub.data.distill.DistillAdjustmentSourceRef
import me.rerere.rikkihub.data.distill.DistillAdjustmentStartRequest
import me.rerere.rikkihub.data.distill.DistillAdjustmentStartResult
import me.rerere.rikkihub.data.distill.DistillAdjustmentWork
import me.rerere.rikkihub.data.distill.DistillCandidate
import me.rerere.rikkihub.data.distill.DistillCandidateConflictException
import me.rerere.rikkihub.data.distill.DistillCandidateTextSpanEdit
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.NotFoundException
import kotlin.uuid.Uuid

@Serializable
private data class DistillAdjustmentAcceptedWebResponse(
    val work: DistillAdjustmentWork,
    val reusedExisting: Boolean = false,
)

@Serializable
private data class DistillAdjustmentRejectedWebResponse(
    val error: String,
    val code: Int,
    val errorCode: String,
    val currentStyleRevision: Long? = null,
    val modelSelection: DistillModelSelection? = null,
    val sources: List<DistillAdjustmentSourceRef> = emptyList(),
    val canFallbackPromptOnly: Boolean = false,
    val currentCandidate: DistillCandidate? = null,
    val work: DistillAdjustmentWork? = null,
)

@Serializable
private data class DistillAdjustmentRetryWebRequest(
    val streamOverride: Boolean? = null,
)

@Serializable
private data class DistillCandidateEditWebRequest(
    val itemId: String,
    val targetBlockId: String? = null,
    val updateTargetBlockId: Boolean = false,
    val content: String? = null,
    val discarded: Boolean? = null,
    val expectedCandidateRevision: Long? = null,
    val spanEdits: List<DistillCandidateTextSpanEdit>? = null,
    val expandToWholeBlock: Boolean = false,
)

@Serializable
private data class DistillCandidateSaveAsWebRequest(
    val operationId: String = "",
    val itemIds: List<String>? = null,
    val newName: String? = null,
    val expectedCandidateRevision: Long? = null,
    val overrideContents: Map<String, String> = emptyMap(),
    val includeBaseBlocks: Boolean = false,
)

@Serializable
private data class DistillCandidateConflictWebResponse(
    val error: String,
    val code: Int = HttpStatusCode.Conflict.value,
    val errorCode: String,
    val currentCandidate: DistillCandidate? = null,
    val expectedRevision: Long? = null,
    val currentRevision: Long? = null,
)

internal suspend fun respondCandidateConflict(
    call: ApplicationCall,
    conflict: DistillCandidateConflictException,
) {
    call.respond(
        HttpStatusCode.Conflict,
        DistillCandidateConflictWebResponse(
            error = conflict.message ?: "Distill candidate conflict",
            code = HttpStatusCode.Conflict.value,
            errorCode = conflict.errorCode,
            currentCandidate = conflict.currentCandidate,
            expectedRevision = conflict.expectedRevision,
            currentRevision = conflict.currentRevision,
        ),
    )
}

internal fun Route.distillAdjustmentRoutes(services: WebDistillServices) {
    val adjustmentService: DistillAdjustmentService? = services.adjustmentService

    // ---- Extended Candidate routes (edit, save-as, single get) ----

    get("/styles/{id}/candidates/{candidateId}") {
        val styleId = call.parameters["id"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing style id")
        val candidateId = call.parameters["candidateId"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing candidate id")
        val cand = services.repository.getCandidate(candidateId)?.takeIf { it.styleId == styleId }
            ?: throw NotFoundException("Distill candidate not found")
        call.respond(HttpStatusCode.OK, cand)
    }

    post("/styles/{id}/candidates/{candidateId}/edit") {
        val styleId = call.parameters["id"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing style id")
        val candidateId = call.parameters["candidateId"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing candidate id")
        val request = call.receive<DistillCandidateEditWebRequest>()
        if (request.itemId.isBlank()) throw BadRequestException("Missing itemId")
        try {
            val updated = services.repository.updateCandidateItem(
                styleId = styleId,
                candidateId = candidateId,
                itemId = request.itemId,
                targetBlockId = request.targetBlockId,
                updateTargetBlockId = request.updateTargetBlockId,
                content = request.content,
                discarded = request.discarded,
                expectedCandidateRevision = request.expectedCandidateRevision,
                spanEdits = request.spanEdits,
                expandToWholeBlock = request.expandToWholeBlock,
            ) ?: throw NotFoundException("Distill candidate not found")
            call.respond(HttpStatusCode.OK, updated)
        } catch (conflict: DistillCandidateConflictException) {
            respondCandidateConflict(call, conflict)
        } catch (invalid: IllegalArgumentException) {
            throw BadRequestException(invalid.message ?: "Invalid candidate edit")
        }
    }

    post("/styles/{id}/candidates/{candidateId}/save-as") {
        val styleId = call.parameters["id"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing style id")
        val candidateId = call.parameters["candidateId"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing candidate id")
        val request = call.receive<DistillCandidateSaveAsWebRequest>()
        val opId = request.operationId.ifBlank { Uuid.random().toString() }
        try {
            val created = services.repository.saveCandidateAsNewStyle(
                styleId = styleId,
                candidateId = candidateId,
                itemIds = request.itemIds?.toSet(),
                newName = request.newName,
                operationId = opId,
                expectedCandidateRevision = request.expectedCandidateRevision,
                overrideContents = request.overrideContents,
                includeBaseBlocks = request.includeBaseBlocks,
            ) ?: throw NotFoundException("Distill candidate or selectable items not found")
            call.respond(HttpStatusCode.OK, created)
        } catch (conflict: DistillCandidateConflictException) {
            respondCandidateConflict(call, conflict)
        }
    }

    // ---- AI Adjustment routes ----

    if (adjustmentService == null) return

    post("/styles/{id}/adjustments/preview") {
        val styleId = call.parameters["id"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing style id")
        val request = call.receive<DistillAdjustmentStartRequest>()
        if (request.styleId.isNotBlank() && request.styleId != styleId) {
            throw BadRequestException("styleId mismatch")
        }
        val preview = adjustmentService.previewAdjustment(request.copy(styleId = styleId))
        call.respond(HttpStatusCode.OK, preview)
    }

    get("/styles/{id}/adjustments") {
        val styleId = call.parameters["id"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing style id")
        services.repository.getStyleDetail(styleId, includeSourceText = false)
            ?: throw NotFoundException("Distill style not found")
        call.respond(HttpStatusCode.OK, adjustmentService.listWorks(styleId))
    }

    post("/styles/{id}/adjustments") {
        val styleId = call.parameters["id"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing style id")
        val request = call.receive<DistillAdjustmentStartRequest>()
        if (request.styleId.isNotBlank() && request.styleId != styleId) {
            throw BadRequestException("styleId mismatch")
        }
        val opId = request.operationId.ifBlank { Uuid.random().toString() }
        when (val result = adjustmentService.startAdjustment(request.copy(styleId = styleId, operationId = opId))) {
            is DistillAdjustmentStartResult.Accepted -> call.respond(
                HttpStatusCode.OK,
                DistillAdjustmentAcceptedWebResponse(
                    work = result.work,
                    reusedExisting = result.reusedExisting,
                ),
            )
            is DistillAdjustmentStartResult.Rejected -> {
                val (status, message) = adjustmentErrorStatusAndMessage(result.errorCode)
                call.respond(
                    status,
                    DistillAdjustmentRejectedWebResponse(
                        error = message,
                        code = status.value,
                        errorCode = result.errorCode,
                        currentStyleRevision = result.currentStyleRevision,
                        modelSelection = result.modelSelection,
                        sources = result.sources,
                        canFallbackPromptOnly = result.canFallbackPromptOnly,
                        currentCandidate = result.currentCandidate,
                    ),
                )
            }
        }
    }

    get("/adjustments/{workId}") {
        val workId = call.parameters["workId"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing workId")
        val work = adjustmentService.getWork(workId)
            ?: throw NotFoundException("Distill adjustment work not found")
        call.respond(HttpStatusCode.OK, work)
    }

    post("/adjustments/{workId}/stop") {
        val workId = call.parameters["workId"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing workId")
        respondAdjustmentControl(call, adjustmentService.stopWork(workId))
    }

    post("/adjustments/{workId}/retry") {
        val workId = call.parameters["workId"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing workId")
        val body = runCatching { call.receive<DistillAdjustmentRetryWebRequest>() }
            .getOrDefault(DistillAdjustmentRetryWebRequest())
        respondAdjustmentControl(call, adjustmentService.retryWork(workId, body.streamOverride))
    }

    get("/works/{wid}") {
        val workId = call.parameters["wid"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing workId")
        val work = adjustmentService.getWork(workId)
            ?: throw NotFoundException("Distill adjustment work not found")
        call.respond(HttpStatusCode.OK, work)
    }

    post("/works/{wid}/stop") {
        val workId = call.parameters["wid"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing workId")
        respondAdjustmentControl(call, adjustmentService.stopWork(workId))
    }

    post("/works/{wid}/resume") {
        val workId = call.parameters["wid"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing workId")
        val body = runCatching { call.receive<DistillAdjustmentRetryWebRequest>() }
            .getOrDefault(DistillAdjustmentRetryWebRequest())
        respondAdjustmentControl(call, adjustmentService.retryWork(workId, body.streamOverride))
    }
}

private suspend fun respondAdjustmentControl(
    call: ApplicationCall,
    result: DistillAdjustmentControlResult,
) {
    when (result) {
        is DistillAdjustmentControlResult.Updated -> call.respond(HttpStatusCode.OK, result.work)
        is DistillAdjustmentControlResult.NotFound ->
            throw NotFoundException("Distill adjustment work not found")
        is DistillAdjustmentControlResult.Rejected -> {
            val (status, message) = adjustmentErrorStatusAndMessage(result.errorCode)
            call.respond(
                status,
                DistillAdjustmentRejectedWebResponse(
                    error = message,
                    code = status.value,
                    errorCode = result.errorCode,
                    work = result.work,
                ),
            )
        }
    }
}

private fun adjustmentErrorStatusAndMessage(errorCode: String): Pair<HttpStatusCode, String> =
    when (errorCode) {
        DistillErrorCodes.STYLE_NOT_FOUND,
        DistillAdjustmentErrorCodes.CANDIDATE_NOT_FOUND,
        DistillAdjustmentErrorCodes.WORK_NOT_FOUND,
            -> HttpStatusCode.NotFound to "Distill adjustment target not found"
        DistillErrorCodes.STYLE_REVISION_CONFLICT,
        DistillErrorCodes.OPERATION_CONFLICT,
        DistillAdjustmentErrorCodes.BLOCK_REVISION_CONFLICT,
        DistillAdjustmentErrorCodes.CANDIDATE_REVISION_CONFLICT,
        DistillAdjustmentErrorCodes.SOURCE_NEEDS_REVIEW,
        DistillAdjustmentErrorCodes.SOURCE_TEXT_UNAVAILABLE,
        DistillAdjustmentErrorCodes.SOURCE_DELETED,
        DistillAdjustmentErrorCodes.WORK_NOT_STOPPABLE,
        DistillAdjustmentErrorCodes.WORK_NOT_RETRYABLE,
            -> HttpStatusCode.Conflict to "Distill adjustment state conflict"
        DistillErrorCodes.SIWC_PHONE_CHAT_ONLY ->
            HttpStatusCode.Forbidden to "Selected model is limited to phone chat"
        DistillErrorCodes.SPEND_LIMIT_REACHED ->
            HttpStatusCode.TooManyRequests to "Provider spend limit reached"
        else -> HttpStatusCode.BadRequest to "Distill adjustment request cannot proceed"
    }

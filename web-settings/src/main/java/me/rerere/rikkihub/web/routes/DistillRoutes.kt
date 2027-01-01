package me.rerere.rikkihub.web.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.document.book.BookReadException
import me.rerere.document.book.BookReadFailure
import me.rerere.rikkihub.data.distill.DistillAdjustmentService
import me.rerere.rikkihub.data.distill.DistillAdoptCandidateRequest
import me.rerere.rikkihub.data.distill.DistillAdoptResult
import me.rerere.rikkihub.data.distill.DistillBatchMode
import me.rerere.rikkihub.data.distill.DistillCandidateConflictException
import me.rerere.rikkihub.data.distill.DistillConfigUpdateResult
import me.rerere.rikkihub.data.distill.DistillCoverFiles
import me.rerere.rikkihub.data.distill.DistillCoverStore
import me.rerere.rikkihub.data.distill.DistillCreateStyleRequest
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillExtractScopeMode
import me.rerere.rikkihub.data.distill.DistillExtractTargetMode
import me.rerere.rikkihub.data.distill.DistillFinalizeResult
import me.rerere.rikkihub.data.distill.DistillFurnaceService
import me.rerere.rikkihub.data.distill.DistillHabitService
import me.rerere.rikkihub.data.distill.DistillJobBrief
import me.rerere.rikkihub.data.distill.DistillJobControlResult
import me.rerere.rikkihub.data.distill.DistillJobService
import me.rerere.rikkihub.data.distill.DistillJobStartResult
import me.rerere.rikkihub.data.distill.DistillLibraryQuery
import me.rerere.rikkihub.data.distill.DistillLibrarySort
import me.rerere.rikkihub.data.distill.DistillMarkdownPrepareResult
import me.rerere.rikkihub.data.distill.DistillMarkdownScope
import me.rerere.rikkihub.data.distill.DistillMarkdownService
import me.rerere.rikkihub.data.distill.DistillMaterialRef
import me.rerere.rikkihub.data.distill.DistillMaterialResult
import me.rerere.rikkihub.data.distill.DistillMaterialService
import me.rerere.rikkihub.data.distill.DistillMergeApplyRequest
import me.rerere.rikkihub.data.distill.DistillMergePreviewRequest
import me.rerere.rikkihub.data.distill.DistillMergePreviewResult
import me.rerere.rikkihub.data.distill.DistillMergeService
import me.rerere.rikkihub.data.distill.DistillMergeUndoRequest
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillPdfAttachOriginalResult
import me.rerere.rikkihub.data.distill.DistillPdfControlParams
import me.rerere.rikkihub.data.distill.DistillPdfControlResult
import me.rerere.rikkihub.data.distill.DistillPdfErrorCodes
import me.rerere.rikkihub.data.distill.DistillPdfImageFormat
import me.rerere.rikkihub.data.distill.DistillPdfImageResult
import me.rerere.rikkihub.data.distill.DistillPdfProofreadParams
import me.rerere.rikkihub.data.distill.DistillPdfProofreadResult
import me.rerere.rikkihub.data.distill.DistillPdfRebuildParams
import me.rerere.rikkihub.data.distill.DistillPdfRebuildResult
import me.rerere.rikkihub.data.distill.DistillPdfService
import me.rerere.rikkihub.data.distill.DistillPdfStartOcrParams
import me.rerere.rikkihub.data.distill.DistillPdfStartResult
import me.rerere.rikkihub.data.distill.DistillPrompt
import me.rerere.rikkihub.data.distill.DistillPromptRequest
import me.rerere.rikkihub.data.distill.DistillRefineActionResult
import me.rerere.rikkihub.data.distill.DistillRefineBulkActionParams
import me.rerere.rikkihub.data.distill.DistillRefineControlParams
import me.rerere.rikkihub.data.distill.DistillRefineErrorCodes
import me.rerere.rikkihub.data.distill.DistillRefineEstimateParams
import me.rerere.rikkihub.data.distill.DistillRefineItemActionParams
import me.rerere.rikkihub.data.distill.DistillRefineRestoreParams
import me.rerere.rikkihub.data.distill.DistillRefineResumeParams
import me.rerere.rikkihub.data.distill.DistillRefineService
import me.rerere.rikkihub.data.distill.DistillRefineStartParams
import me.rerere.rikkihub.data.distill.DistillRefineStartResult
import me.rerere.rikkihub.data.distill.DistillRepository
import me.rerere.rikkihub.data.distill.DistillRestoreResult
import me.rerere.rikkihub.data.distill.DistillRetryJobParams
import me.rerere.rikkihub.data.distill.DistillRevisionConflictException
import me.rerere.rikkihub.data.distill.DistillPublicationRequired
import me.rerere.rikkihub.data.distill.DistillSelectionActionResult
import me.rerere.rikkihub.data.distill.DistillSelectionErrorCodes
import me.rerere.rikkihub.data.distill.DistillSelectionProceedRequest
import me.rerere.rikkihub.data.distill.DistillSelectionResumeRequest
import me.rerere.rikkihub.data.distill.DistillSelectionReuseRequest
import me.rerere.rikkihub.data.distill.DistillSelectionReviewAction
import me.rerere.rikkihub.data.distill.DistillSelectionService
import me.rerere.rikkihub.data.distill.DistillSelectionStartRequest
import me.rerere.rikkihub.data.distill.DistillSelectionStartResult
import me.rerere.rikkihub.data.distill.DistillSelectionUpdateQueryRequest
import me.rerere.rikkihub.data.distill.DistillSessionService
import me.rerere.rikkihub.data.distill.DistillStartJobParams
import me.rerere.rikkihub.data.distill.DistillStyleAlreadyExistsException
import me.rerere.rikkihub.data.distill.DistillStyleUpdateRequest
import me.rerere.rikkihub.data.distill.DistillStyleUpdateResult
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTemplateLoader
import me.rerere.rikkihub.data.distill.DistillTemplateSaveRequest
import me.rerere.rikkihub.data.distill.DistillTemplateSaveResult
import me.rerere.rikkihub.data.distill.DistillTextSplitService
import me.rerere.rikkihub.data.distill.DistillTier
import me.rerere.rikkihub.data.distill.DistillTrialService
import me.rerere.rikkihub.data.distill.ForgeCommand
import me.rerere.rikkihub.data.distill.ForgeFailure
import me.rerere.rikkihub.data.distill.ForgeProjectionRequest
import me.rerere.rikkihub.data.distill.InvalidDistillCoverException
import me.rerere.rikkihub.data.distill.TrialFailure
import me.rerere.rikkihub.data.mutation.MutationActor
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.web.NotFoundException
import kotlin.uuid.Uuid

/** Web API dependencies for `/api/distill` routes, shared with mobile Compose. */
class WebDistillServices(
    val repository: DistillRepository,
    val coverStore: DistillCoverStore,
    val materials: DistillMaterialService,
    val templateLoader: DistillTemplateLoader,
    val jobService: DistillJobService,
    val mergeService: DistillMergeService,
    val appScope: CoroutineScope,
    val canSweepCovers: () -> Boolean,
    val selectionService: DistillSelectionService? = null,
    val refineService: DistillRefineService? = null,
    val markdownService: DistillMarkdownService? = null,
    val pdfService: DistillPdfService? = null,
    val trialService: DistillTrialService? = null,
    val habitService: DistillHabitService? = null,
    val adjustmentService: DistillAdjustmentService? = null,
    val furnaceService: DistillFurnaceService? = null,
    val splitService: DistillTextSplitService? = null,
    val sessionService: DistillSessionService? = null,
)

/**
 * Mounted under `/api` inside `installWebSettingsRoutes` so both auth modes
 * (`WEB_OPEN_PROVIDER` and `WEB_JWT_PROVIDER`) and `installWebApiBoundary` cover every endpoint.
 */
fun Route.distillRoutes(services: WebDistillServices) {
    route("/distill") {
        get("/assistants/{assistant}/links/{entry}") {
            val source = services.mergeService.linkedEntry(
                requirePathParam(call, "assistant", "assistant id"),
                requirePathParam(call, "entry", "entry id"),
            ) ?: throw NotFoundException("Style link no longer exists")
            val style = source.styleId?.let { services.repository.getStyleDetail(it, includeSourceText = false) }
                ?: throw NotFoundException("Style not found")
            val block = style.blocks.singleOrNull { it.id == source.blockId }
                ?: throw NotFoundException("Style block not found")
            call.respond(
                HttpStatusCode.OK,
                DistillLinkedBlockWebResponse(style.id, style.name, style.revision, block.id, block.title, block.content),
            )
        }

        // ---- Covers ----

        get("/covers/{id}") {
            val coverId = call.parameters["id"]?.takeIf { DistillCoverFiles.isValidCoverId(it) }
                ?: throw NotFoundException("Distill cover not found")
            val handle = services.coverStore.resolveReadableCover(coverId)
                ?: throw NotFoundException("Distill cover not found")
            call.response.header(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.respondOutputStream(
                contentType = ContentType.parse(handle.mimeType),
                contentLength = handle.sizeBytes,
            ) {
                withContext(Dispatchers.IO) {
                    handle.file.inputStream().buffered(64 * 1024).use { input ->
                        input.copyTo(this@respondOutputStream)
                    }
                }
            }
        }

        distillStyleFileRoutes(services)
        distillTemplateFileRoutes(services)
        distillMaterialRoutes(services)
        services.markdownService?.let { distillMarkdownRoutes(it) }
        services.pdfService?.let { distillPdfRoutes(it) }
        services.selectionService?.let { distillSelectionRoutes(it) }
        services.refineService?.let { distillRefineRoutes(it) }
        services.trialService?.let { distillTrialRoutes(it) }
        services.habitService?.let { distillHabitRoutes(it) }
        distillAdjustmentRoutes(services)
        services.furnaceService?.let { furnace ->
            distillFurnaceRoutes(furnace)
            services.splitService?.let { distillExchangeRoutes(furnace, it) }
        }
        if (services.sessionService != null) {
            distillSessionRoutes(services.sessionService, services.repository, services.trialService)
            forgeBookRoutes(services.sessionService.books)
        } else if (services.trialService != null) {
            get("/sessions/tasks") {
                call.respondSession { services.trialService.publicTasks() }
            }
        }

        // ---- Styles & Library ----

        get("/styles") {
            val query = parseLibraryQuery(call)
            call.respond(HttpStatusCode.OK, loadStylesResponse(services, query))
        }

        post("/styles") {
            val request = call.receive<DistillCreateStyleRequest>()
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            val normalizedCoverId = request.coverId?.takeIf { it.isNotBlank() }
            if (normalizedCoverId != null && !DistillCoverFiles.isValidCoverId(normalizedCoverId)) {
                throw BadRequestException("Invalid coverId")
            }
            try {
                val created = services.repository.createStyle(request.copy(coverId = normalizedCoverId))
                call.respond(HttpStatusCode.Created, created)
            } catch (exists: DistillStyleAlreadyExistsException) {
                val existing = if (!exists.deleted) {
                    val liveBrief = services.jobService.listAttentionJobs()
                        .firstOrNull { it.styleId == exists.styleId }
                    services.repository.getStyleDetail(
                        styleId = exists.styleId,
                        includeSourceText = true,
                        activeJob = liveBrief,
                    )
                } else {
                    null
                }
                call.respond(
                    HttpStatusCode.Conflict,
                    DistillStyleAlreadyExistsWebResponse(
                        error = if (exists.deleted) {
                            "Distill style was already deleted"
                        } else {
                            "Distill style already exists"
                        },
                        code = HttpStatusCode.Conflict.value,
                        errorCode = "style_already_exists",
                        styleId = exists.styleId,
                        deleted = exists.deleted,
                        currentStyleRevision = existing?.revision,
                        currentStyle = existing,
                    ),
                )
            }
        }

        post("/styles/combine") {
            val request = call.receive<DistillCombineStylesWebRequest>()
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            if (request.selections.isEmpty()) throw BadRequestException("Missing combine selections")
            val created = services.repository.combineStyles(
                name = request.name,
                selections = request.selections,
                operationId = request.operationId,
            ) ?: throw NotFoundException("No valid style blocks found to combine")
            call.respond(HttpStatusCode.Created, created)
        }

        post("/styles/order") {
            val request = call.receive<DistillReorderStylesWebRequest>()
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            services.repository.reorderStyles(
                orderedIds = request.orderedIds,
                operationId = request.operationId,
            )
            call.respond(HttpStatusCode.OK, loadStylesResponse(services))
        }

        get("/styles/{id}") {
            val styleId = requirePathParam(call, "id", "style id")
            val liveBrief = services.jobService.latestJobBrief(styleId)
            val detail = services.repository.getStyleDetail(
                styleId = styleId,
                includeSourceText = true,
                activeJob = liveBrief,
            ) ?: throw NotFoundException("Distill style not found")
            call.respond(HttpStatusCode.OK, detail)
        }

        post("/styles/{id}") {
            val styleId = requirePathParam(call, "id", "style id")
            val request = call.receive<DistillStyleUpdateRequest>()
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            if (request.styleId.isNotBlank() && request.styleId != styleId) {
                throw BadRequestException("styleId mismatch")
            }
            val coverChange = request.metadataPatch?.coverId
            if (coverChange != null) {
                val nextCover = coverChange.next
                if (nextCover != null && !DistillCoverFiles.isValidCoverId(nextCover)) {
                    throw BadRequestException("Invalid coverId")
                }
            }
            val normalized = if (request.styleId.isBlank()) request.copy(styleId = styleId) else request
            val result: DistillStyleUpdateResult = services.repository.updateStyle(normalized)
            if (coverChange != null && result.appliedField("coverId")) {
                scheduleDistillCoverOrphanSweep(services)
            }
            call.respond<DistillStyleUpdateResult>(HttpStatusCode.OK, result)
        }

        post("/styles/{id}/duplicate") {
            val styleId = requirePathParam(call, "id", "style id")
            val request = receiveOptionalJson(call) { DistillDuplicateStyleWebRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            val created = services.repository.duplicateStyle(
                styleId = styleId,
                newName = request.name,
                operationId = request.operationId,
            ) ?: throw NotFoundException("Distill style not found")
            call.respond(HttpStatusCode.Created, created)
        }

        post("/styles/{id}/delete") {
            val styleId = requirePathParam(call, "id", "style id")
            val request = receiveOptionalJson(call) { DistillDeleteStyleWebRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            try {
                val result = services.repository.softDeleteStyle(
                    styleId = styleId,
                    operationId = request.operationId,
                    impactFingerprint = request.impactFingerprint,
                    resolutions = request.resolutions,
                )
                call.respond(HttpStatusCode.OK, result)
            } catch (required: DistillPublicationRequired) {
                call.respond(HttpStatusCode.Conflict, DistillPublicationWebResponse(required.preview))
            }
        }

        post("/styles/{id}/restore") {
            val styleId = requirePathParam(call, "id", "style id")
            val request = receiveOptionalJson(call) { DistillRestoreStyleWebRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            val restored = services.repository.restoreSoftDeletedStyle(
                styleId = styleId,
                operationId = request.operationId,
                deleteOperationId = request.undoOperationId,
            ) ?: throw NotFoundException("Distill style not found")
            call.respond(HttpStatusCode.OK, restored)
        }

        post("/styles/{id}/cover") {
            val styleId = requirePathParam(call, "id", "style id")
            services.repository.getStyleDetail(styleId, includeSourceText = false)
                ?: throw NotFoundException("Distill style not found")

            val ownerPin = "web-cover-upload:${Uuid.random()}"
            var publishedCoverId: String? = null
            var operationId: String? = null
            var baseRevision: Long? = null
            var coverPersisted = false
            try {
                val multipart = call.receiveMultipart()
                while (true) {
                    val part = multipart.readPart() ?: break
                    try {
                        when (part) {
                            is PartData.FormItem -> when (part.name) {
                                "operationId" -> operationId = part.value.takeIf { it.isNotBlank() }
                                "baseRevision" -> baseRevision = part.value.trim().toLongOrNull()
                            }
                            is PartData.FileItem -> {
                                if (publishedCoverId == null) {
                                    val published = try {
                                        withContext(Dispatchers.IO) {
                                            part.provider().toInputStream().use { input ->
                                                services.coverStore.saveCoverFromStream(
                                                    input = input,
                                                    ownerPin = ownerPin,
                                                )
                                            }
                                        }
                                    } catch (_: InvalidDistillCoverException) {
                                        throw CodedApiException(
                                            status = HttpStatusCode.BadRequest,
                                            errorCode = "invalid_cover_image",
                                            message = "Invalid or unsupported cover image",
                                        )
                                    }
                                    publishedCoverId = published.coverId
                                }
                            }
                            else -> Unit
                        }
                    } finally {
                        part.dispose()
                    }
                }
                val coverId = publishedCoverId
                    ?: throw BadRequestException("Missing cover file")
                val result = services.repository.updateStyleCover(
                    styleId = styleId,
                    coverId = coverId,
                    baseRevision = baseRevision,
                    operationId = operationId ?: Uuid.random().toString(),
                )
                when (result) {
                    is DistillStyleUpdateResult.Applied -> {
                        coverPersisted = true
                        call.respond(HttpStatusCode.OK, result.style)
                    }
                    is DistillStyleUpdateResult.PartialConflict -> {
                        if ("coverId" in result.appliedFields || result.fieldConflicts.none { it.field == "coverId" }) {
                            coverPersisted = true
                            call.respond(HttpStatusCode.OK, result.style)
                        } else {
                            throw CodedApiException(
                                status = HttpStatusCode.Conflict,
                                errorCode = DistillErrorCodes.STYLE_REVISION_CONFLICT,
                                message = "Style cover conflict",
                            )
                        }
                    }
                    is DistillStyleUpdateResult.NotFound -> throw NotFoundException("Distill style not found")
                }
            } finally {
                services.coverStore.releaseRetained(ownerPin)
                if (coverPersisted || publishedCoverId != null) {
                    scheduleDistillCoverOrphanSweep(services)
                }
            }
        }

        post("/styles/{id}/cover/remove") {
            val styleId = requirePathParam(call, "id", "style id")
            val request = receiveOptionalJson(call) { DistillRemoveCoverWebRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            val result = services.repository.updateStyleCover(
                styleId = styleId,
                coverId = null,
                baseRevision = request.baseRevision,
                operationId = request.operationId,
            )
            when (result) {
                is DistillStyleUpdateResult.Applied -> {
                    scheduleDistillCoverOrphanSweep(services)
                    call.respond(HttpStatusCode.OK, result.style)
                }
                is DistillStyleUpdateResult.PartialConflict -> {
                    if ("coverId" in result.appliedFields || result.fieldConflicts.none { it.field == "coverId" }) {
                        scheduleDistillCoverOrphanSweep(services)
                        call.respond(HttpStatusCode.OK, result.style)
                    } else {
                        throw CodedApiException(
                            status = HttpStatusCode.Conflict,
                            errorCode = DistillErrorCodes.STYLE_REVISION_CONFLICT,
                            message = "Style cover conflict",
                        )
                    }
                }
                is DistillStyleUpdateResult.NotFound -> throw NotFoundException("Distill style not found")
            }
        }

        // ---- Versions & Finalization ----

        get("/styles/{id}/versions") {
            val styleId = requirePathParam(call, "id", "style id")
            services.repository.getStyleDetail(styleId, includeSourceText = false)
                ?: throw NotFoundException("Distill style not found")
            call.respond(HttpStatusCode.OK, services.repository.listVersions(styleId))
        }

        post("/styles/{id}/versions") {
            val styleId = requirePathParam(call, "id", "style id")
            val request = receiveOptionalJson(call) { DistillCreateVersionWebRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            try {
                val created = services.repository.createVersion(
                    styleId = styleId,
                    name = request.name.orEmpty(),
                    operationId = request.operationId,
                    baseRevision = request.baseRevision,
                ) ?: throw NotFoundException("Distill style not found")
                call.respond(HttpStatusCode.Created, created)
            } catch (conflict: DistillRevisionConflictException) {
                respondRevisionConflict(call, conflict, "Style changed before saving version")
            }
        }

        get("/styles/{id}/versions/{versionId}") {
            val styleId = requirePathParam(call, "id", "style id")
            val versionId = requirePathParam(call, "versionId", "version id")
            val detail = services.repository.getVersionDetail(versionId)
                ?.takeIf { it.summary.styleId == styleId }
                ?: throw NotFoundException("Distill version not found")
            call.respond(HttpStatusCode.OK, detail)
        }

        post("/styles/{id}/versions/{versionId}/restore") {
            val styleId = requirePathParam(call, "id", "style id")
            val versionId = requirePathParam(call, "versionId", "version id")
            val request = receiveOptionalJson(call) { DistillRestoreVersionWebRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            try {
                val result: DistillRestoreResult = services.repository.restoreVersion(
                    styleId = styleId,
                    versionId = versionId,
                    blockIds = request.blockIds,
                    operationId = request.operationId,
                    baseRevision = request.baseRevision,
                    baseBlockRevisions = request.baseBlockRevisions,
                )
                call.respond<DistillRestoreResult>(HttpStatusCode.OK, result)
            } catch (conflict: DistillRevisionConflictException) {
                respondRevisionConflict(call, conflict, "Style changed before restoring version")
            }
        }

        post("/styles/{id}/versions/{versionId}/duplicate") {
            val styleId = requirePathParam(call, "id", "style id")
            val versionId = requirePathParam(call, "versionId", "version id")
            val request = receiveOptionalJson(call) { DistillDuplicateStyleWebRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            val created = services.repository.duplicateFromVersion(
                styleId = styleId,
                versionId = versionId,
                newName = request.name,
                operationId = request.operationId,
            ) ?: throw NotFoundException("Distill version not found")
            call.respond(HttpStatusCode.Created, created)
        }

        post("/styles/{id}/finalize") {
            val styleId = requirePathParam(call, "id", "style id")
            val request = receiveOptionalJson(call) { DistillFinalizeWebRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            try {
                val result: DistillFinalizeResult = services.repository.finalizeStyle(
                    impactFingerprint = request.impactFingerprint,
                    resolutions = request.resolutions,
                    styleId = styleId,
                    blockIds = request.blockIds,
                    name = request.name.orEmpty(),
                    operationId = request.operationId,
                    baseRevision = request.baseRevision,
                    baseBlockRevisions = request.baseBlockRevisions,
                )
                call.respond<DistillFinalizeResult>(HttpStatusCode.OK, result)
            } catch (required: DistillPublicationRequired) {
                call.respond(HttpStatusCode.Conflict, DistillPublicationWebResponse(required.preview))
            } catch (conflict: DistillRevisionConflictException) {
                respondRevisionConflict(call, conflict, "Style changed before finalizing")
            }
        }

        post("/styles/{id}/finalize/undo") {
            val styleId = requirePathParam(call, "id", "style id")
            val request = receiveOptionalJson(call) { DistillUndoFinalizeWebRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            try {
                val updated = services.repository.undoFinalizeStyle(
                    impactFingerprint = request.impactFingerprint,
                    resolutions = request.resolutions,
                    styleId = styleId,
                    clearFinalization = request.clearFinalization,
                    previousFinalizedVersionId = request.previousFinalizedVersionId,
                    previousFinalizedBlockVersions = request.previousFinalizedBlockVersions,
                    operationId = request.operationId,
                    baseRevision = request.baseRevision,
                    expectedFinalizedVersionId = request.expectedFinalizedVersionId,
                    expectedFinalizedBlockVersions = request.expectedFinalizedBlockVersions,
                ) ?: throw NotFoundException("Distill style not found")
                call.respond(HttpStatusCode.OK, updated)
            } catch (required: DistillPublicationRequired) {
                call.respond(HttpStatusCode.Conflict, DistillPublicationWebResponse(required.preview))
            } catch (conflict: DistillRevisionConflictException) {
                respondRevisionConflict(call, conflict, "Style changed before undoing finalization")
            }
        }

        get("/styles/{id}/publication-conflicts") {
            val styleId = requirePathParam(call, "id", "style id")
            call.respond(HttpStatusCode.OK, services.repository.listPublicationConflicts(styleId))
        }

        post("/styles/{id}/publication-conflicts/{operationId}/dismiss") {
            val styleId = requirePathParam(call, "id", "style id")
            val operationId = requirePathParam(call, "operationId", "operation id")
            val belongs = services.repository.listPublicationConflicts(styleId).any { it.operationId == operationId }
            val dismissed = if (belongs) services.repository.dismissPublicationConflict(operationId) else false
            call.respond(HttpStatusCode.OK, DistillDiscardWebResponse(discarded = dismissed))
        }

        // ---- Candidates ----

        get("/styles/{id}/candidates") {
            val styleId = requirePathParam(call, "id", "style id")
            services.repository.getStyleDetail(styleId, includeSourceText = false)
                ?: throw NotFoundException("Distill style not found")
            call.respond(HttpStatusCode.OK, services.repository.listCandidates(styleId))
        }

        post("/styles/{id}/candidates/{candidateId}/adopt") {
            val styleId = requirePathParam(call, "id", "style id")
            val candidateId = requirePathParam(call, "candidateId", "candidate id")
            val request = call.receive<DistillAdoptCandidateRequest>()
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            if (request.styleId.isNotBlank() && request.styleId != styleId) {
                throw BadRequestException("styleId mismatch")
            }
            if (request.candidateId.isNotBlank() && request.candidateId != candidateId) {
                throw BadRequestException("candidateId mismatch")
            }
            try {
                val result: DistillAdoptResult = services.repository.adoptCandidate(
                    request.copy(styleId = styleId, candidateId = candidateId),
                )
                call.respond<DistillAdoptResult>(HttpStatusCode.OK, result)
            } catch (conflict: DistillCandidateConflictException) {
                respondCandidateConflict(call, conflict)
            }
        }

        post("/styles/{id}/candidates/{candidateId}/discard") {
            val styleId = requirePathParam(call, "id", "style id")
            val candidateId = requirePathParam(call, "candidateId", "candidate id")
            receiveOptionalJson(call) { DistillOperationWebRequest() }
            val discarded = services.repository.discardCandidate(
                styleId = styleId,
                candidateId = candidateId,
            )
            call.respond(HttpStatusCode.OK, DistillDiscardWebResponse(discarded = discarded))
        }

        // ---- Templates ----

        get("/templates") {
            val userTemplates = services.repository.listUserTemplates()
            call.respond(HttpStatusCode.OK, services.templateLoader.listAllTemplates(userTemplates))
        }

        post("/templates") {
            val request = call.receive<DistillTemplateSaveRequest>()
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            val result: DistillTemplateSaveResult = services.repository.saveUserTemplate(request)
            call.respond<DistillTemplateSaveResult>(HttpStatusCode.OK, result)
        }

        post("/templates/{id}/delete") {
            val templateId = requirePathParam(call, "id", "template id")
            receiveOptionalJson(call) { DistillOperationWebRequest() }
            if (isBuiltInTemplateId(templateId)) {
                throw CodedApiException(
                    status = HttpStatusCode.Forbidden,
                    errorCode = "built_in_read_only",
                    message = "Built-in distill template is read-only",
                )
            }
            val deleted = services.repository.softDeleteUserTemplate(templateId)
            call.respond(HttpStatusCode.OK, DistillDeleteWebResponse(deleted = deleted))
        }

        post("/templates/{id}/restore") {
            val templateId = requirePathParam(call, "id", "template id")
            val request = receiveOptionalJson(call) { DistillRestoreTemplateWebRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            if (isBuiltInTemplateId(templateId)) {
                throw CodedApiException(
                    status = HttpStatusCode.Forbidden,
                    errorCode = "built_in_read_only",
                    message = "Built-in distill template is read-only",
                )
            }
            val existing = services.repository.getUserTemplate(templateId)
            val baselineId = request.baselineTemplateId?.takeIf { it.isNotBlank() }
            if (existing == null && baselineId == null) {
                val restored = services.repository.restoreSoftDeletedUserTemplate(templateId)
                    ?: throw NotFoundException("Distill template not found")
                call.respond(HttpStatusCode.OK, restored)
                return@post
            }
            val builtIns = services.templateLoader.loadBuiltIns()
            val baseline = baselineId?.let { id ->
                builtIns.findById(id) ?: services.repository.getUserTemplate(id)
            } ?: existing?.baseBuiltInId?.let { builtIns.findById(it) }
                ?: builtIns.forTier(existing?.tier ?: DistillTier.BRIEF)
            when (
                val result = services.repository.restoreUserTemplateFromBaseline(
                    templateId = templateId,
                    baseline = baseline,
                    operationId = request.operationId,
                )
            ) {
                is DistillTemplateSaveResult.Saved -> call.respond(HttpStatusCode.OK, result.template)
                is DistillTemplateSaveResult.BuiltInReadOnly -> throw CodedApiException(
                    status = HttpStatusCode.Forbidden,
                    errorCode = "built_in_read_only",
                    message = "Built-in distill template is read-only",
                )
                is DistillTemplateSaveResult.Conflict -> throw CodedApiException(
                    status = HttpStatusCode.Conflict,
                    errorCode = "template_conflict",
                    message = "Distill template conflict",
                )
            }
        }

        // ---- Config ----

        get("/config") {
            call.respond(HttpStatusCode.OK, services.repository.getConfig())
        }

        post("/config") {
            val raw = call.receive<JsonObject>()
            val parsed = parseDistillConfigWebRequest(raw)
            val base = parsed.base
            if (base == null) {
                val updated = services.repository.patchConfig(parsed.patch)
                call.respond(HttpStatusCode.OK, updated)
                return@post
            }
            when (
                val result = services.repository.updateConfig(
                    base = base,
                    patch = parsed.patch,
                    forceOverwriteFields = parsed.forceOverwriteFields,
                )
            ) {
                is DistillConfigUpdateResult.Applied -> {
                    call.respond(HttpStatusCode.OK, result.config)
                }
                is DistillConfigUpdateResult.PartialConflict -> {
                    call.respond(
                        HttpStatusCode.Conflict,
                        DistillConfigConflictWebResponse(
                            error = "Distill config conflict",
                            code = HttpStatusCode.Conflict.value,
                            errorCode = "config_conflict",
                            config = result.config,
                            appliedFields = result.appliedFields,
                            conflicts = result.conflicts,
                        ),
                    )
                }
            }
        }

        // ---- Dual Preview ----

        post("/preview") {
            val request = call.receive<DistillPreviewWebRequest>()
            val builtIns = services.templateLoader.loadBuiltIns()
            val styleDetail = request.styleId?.takeIf { it.isNotBlank() }?.let { id ->
                services.repository.getStyleDetail(
                    styleId = id,
                    includeSourceText = request.target == "model" && request.sourceText == null,
                )
            }
            val template = request.template ?: resolveTemplateForWeb(
                services = services,
                templateId = request.templateId ?: styleDetail?.templateId,
                fallbackSnapshot = styleDetail?.templateSnapshot,
            )
            when (request.target) {
                "model" -> {
                    val rawSource = request.sourceText ?: styleDetail?.source?.content.orEmpty()
                    val scopeMode = request.extractScopeMode
                        ?: styleDetail?.extractScopeMode
                        ?: DistillExtractScopeMode.FULL
                    val selection = request.selection ?: styleDetail?.selection
                    val isSelection = scopeMode == DistillExtractScopeMode.SELECTION
                    if (isSelection && (selection == null || selection.isEmpty ||
                            selection.minOffset < 0 || selection.maxOffset > rawSource.length ||
                            (request.sourceText == null && (selection.sourceId != styleDetail?.source?.id ||
                                selection.sourceVersion != styleDetail?.source?.version)))) {
                        throw BadRequestException("Missing or stale source selection")
                    }
                    val effectiveSource = if (isSelection) {
                        DistillPrompt.sliceSourceText(rawSource, selection)
                    } else {
                        rawSource
                    }
                    val targetMode = request.extractTargetMode
                        ?: styleDetail?.extractTargetMode
                        ?: DistillExtractTargetMode.FULL
                    val selectedIds = if (targetMode == DistillExtractTargetMode.PARTIAL) {
                        request.selectedBlockIds ?: styleDetail?.selectedBlockIds
                    } else {
                        null
                    }
                    val effectiveTemplate = DistillPrompt.bindTemplateToStyle(
                        template, styleDetail?.blocks.orEmpty(),
                    )
                    val modelPreview = DistillPrompt.previewForModel(
                        request = DistillPromptRequest(
                            template = effectiveTemplate,
                            sourceText = effectiveSource,
                            sourceTitle = request.sourceTitle
                                ?: styleDetail?.source?.title?.takeIf { it.isNotBlank() },
                            isSelectionScope = isSelection || request.isExcerpt,
                            isSampledScope = request.isSampled,
                            selectedBlockIds = selectedIds,
                            generalPromptOverride = request.generalPromptOverride,
                            outputFormatOverride = request.outputFormatOverride ?: styleDetail?.outputFormat,
                            blockOverrides = request.blockOverrides,
                            customInstruction = DistillPrompt.instructions(
                                request.supplementText ?: styleDetail?.supplementText.orEmpty(),
                                services.repository.getConfig().enabledHabitReference,
                            ),
                            allowSampleSource = request.allowSampleSource,
                        ),
                        builtIns = builtIns,
                    )
                    call.respond(
                        HttpStatusCode.OK,
                        DistillPreviewWebResponse(target = "model", modelPreview = modelPreview),
                    )
                }

                "assistant" -> {
                    val currentBlocks = request.blocks?.map { it.toFormatInput() }
                        ?: styleDetail?.blocks?.map { it.toFormatInput() }.orEmpty()
                    val assistantPreview = DistillPrompt.previewForAssistant(
                        template = template,
                        currentBlocks = currentBlocks,
                        outputFormatOverride = request.outputFormatOverride ?: styleDetail?.outputFormat,
                    )
                    call.respond(
                        HttpStatusCode.OK,
                        DistillPreviewWebResponse(target = "assistant", assistantPreview = assistantPreview),
                    )
                }

                else -> throw BadRequestException("Unsupported preview target")
            }
        }

        // ---- Jobs ----

        post("/jobs") {
            val request = call.receive<DistillStartJobWebRequest>()
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            val retryJobId = request.retryOfJobId?.takeIf { it.isNotBlank() }
            val result = if (retryJobId != null) {
                if (request.styleId.isNotBlank()) {
                    val prior = services.jobService.getJob(retryJobId)
                    if (prior != null && prior.styleId != request.styleId) {
                        throw BadRequestException("styleId does not match retryOfJobId")
                    }
                }
                services.jobService.retry(
                    DistillRetryJobParams(
                        operationId = request.operationId,
                        jobId = retryJobId,
                        streamOverride = request.modelConfig?.streamOverride,
                        modelOverride = request.modelConfig,
                        selectionOverride = request.selection,
                        selectedBlockIds = request.selectedBlockIds,
                        supplementOverride = request.supplementText,
                        resendUnconfirmed = request.resendUnconfirmed,
                        useFinishedBatches = request.useFinishedBatches,
                    ),
                )
            } else {
                services.jobService.start(toStartJobParams(request))
            }
            respondJobStartResult(call, result)
        }

        post("/jobs/separate") {
            val request = call.receive<DistillStartJobWebRequest>()
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            if (request.retryOfJobId != null) {
                throw BadRequestException("retryOfJobId is not supported on /jobs/separate")
            }
            val materials = request.materials?.takeIf { it.isNotEmpty() }
                ?: throw BadRequestException("Missing materials")
            val params = toStartJobParams(request)
            val results = services.jobService.startSeparate(params)
            val items = results.mapIndexed { index, itemResult ->
                val materialId = if (results.size == materials.size) materials[index].id else null
                when (itemResult) {
                    is DistillJobStartResult.Accepted -> DistillSeparateJobItemWebResponse(
                        materialId = materialId,
                        accepted = true,
                        reusedExisting = itemResult.reusedExisting,
                        snapshot = itemResult.snapshot.forWeb(),
                    )
                    is DistillJobStartResult.Rejected -> DistillSeparateJobItemWebResponse(
                        materialId = materialId,
                        accepted = false,
                        rejection = toRejectedWebResponse(itemResult),
                    )
                }
            }
            call.respond(
                HttpStatusCode.OK,
                DistillSeparateJobsWebResponse(
                    operationId = request.operationId,
                    items = items,
                ),
            )
        }

        post("/jobs/{id}/retry") {
            val jobId = requirePathParam(call, "id", "job id")
            val request = receiveOptionalJson(call) { DistillRetryJobWebRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            if (request.jobId.isNotBlank() && request.jobId != jobId) {
                throw BadRequestException("jobId mismatch")
            }
            val result = services.jobService.retry(
                DistillRetryJobParams(
                    operationId = request.operationId,
                    jobId = jobId,
                    streamOverride = request.streamOverride,
                    modelOverride = request.modelOverride,
                    selectionOverride = request.selectionOverride,
                    selectedBlockIds = request.selectedBlockIds,
                    supplementOverride = request.supplementOverride,
                    resendUnconfirmed = request.resendUnconfirmed,
                    useFinishedBatches = request.useFinishedBatches,
                ),
            )
            respondJobStartResult(call, result)
        }

        get("/jobs/{id}") {
            val jobId = requirePathParam(call, "id", "job id")
            val snapshot = services.jobService.getJobSnapshot(jobId)
                ?: throw NotFoundException("Distill job not found")
            call.respond(HttpStatusCode.OK, snapshot.forWeb())
        }

        post("/jobs/{id}/stop") {
            val jobId = requirePathParam(call, "id", "job id")
            receiveOptionalJson(call) { DistillOperationWebRequest() }
            when (val result = services.jobService.stop(jobId)) {
                is DistillJobControlResult.Updated -> call.respond(HttpStatusCode.OK, result.snapshot.forWeb())
                is DistillJobControlResult.NotFound -> throw NotFoundException("Distill job not found")
            }
        }

        post("/jobs/{id}/pause") {
            val jobId = requirePathParam(call, "id", "job id")
            receiveOptionalJson(call) { DistillOperationWebRequest() }
            when (val result = services.jobService.pause(jobId)) {
                is DistillJobControlResult.Updated -> call.respond(HttpStatusCode.OK, result.snapshot.forWeb())
                is DistillJobControlResult.NotFound -> throw NotFoundException("Distill job not found")
            }
        }

        // ---- Independent Assistant Merge ----

        post("/merge/preview") {
            val request = call.receive<DistillMergePreviewRequest>()
            val result: DistillMergePreviewResult = services.mergeService.preview(request)
            call.respond<DistillMergePreviewResult>(HttpStatusCode.OK, result)
        }

        post("/merge") {
            val request = call.receive<DistillMergeApplyRequest>()
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            val result = services.mergeService.apply(request, actor = MutationActor.WEB)
            call.respond(HttpStatusCode.OK, result)
        }

        post("/merge/undo") {
            val request = call.receive<DistillMergeUndoRequest>()
            if (request.mergeOperationId.isBlank()) throw BadRequestException("Missing mergeOperationId")
            val result = services.mergeService.undo(request, actor = MutationActor.WEB)
            call.respond(HttpStatusCode.OK, result)
        }
    }
}

internal fun scheduleDistillCoverOrphanSweep(services: WebDistillServices) {
    services.appScope.launch(Dispatchers.IO) {
        try {
            services.coverStore.sweepOrphans(
                collectReferencedCoverIds = services.repository::referencedCoverIds,
                canSweepNow = services.canSweepCovers,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Orphan sweep is best-effort; startup maintenance retries on next launch.
        }
    }
}

private fun Route.distillMaterialRoutes(services: WebDistillServices) {
    val materials = services.materials

    get("/styles/{id}/materials") {
        val styleId = requirePathParam(call, "id", "style id")
        if (!services.repository.styleExists(styleId)) throw NotFoundException("Distill style not found")
        call.respond(DistillMaterialsWebResponse(materials.list(styleId)))
    }

    post("/styles/{id}/materials") {
        val styleId = requirePathParam(call, "id", "style id")
        val materialId = call.request.queryParameters["materialId"]?.let(Uuid::parseOrNull)
            ?: throw BadRequestException("Invalid materialId")
        val append = when (call.request.queryParameters["append"]?.trim()?.lowercase()) {
            null, "", "false" -> false
            "true" -> true
            else -> throw BadRequestException("Invalid append")
        }
        val multipart = call.receiveMultipart(formFieldLimit = Long.MAX_VALUE)
        while (true) {
            val part = multipart.readPart() ?: throw BadRequestException("Missing book file")
            try {
                if (part !is PartData.FileItem) continue
                val safeFileName = part.originalFileName.orEmpty()
                    .substringAfterLast('/')
                    .substringAfterLast('\\')
                val material = bookReading {
                    try {
                        withContext(Dispatchers.IO) {
                            part.provider().toInputStream().use { input ->
                                materials.import(
                                    styleId = styleId,
                                    materialId = materialId.toString(),
                                    fileName = safeFileName,
                                    input = input,
                                    append = append,
                                )
                            }
                        }
                    } catch (_: IllegalArgumentException) {
                        throw BadRequestException("Invalid material import")
                    }
                } ?: throw NotFoundException("Distill style not found")
                call.respond(HttpStatusCode.Created, material)
                return@post
            } finally {
                part.dispose()
            }
        }
    }

    post("/styles/{id}/materials/paste") {
        val styleId = requirePathParam(call, "id", "style id")
        val request = call.receive<DistillPasteMaterialWebRequest>()
        val materialId = request.materialId.let(Uuid::parseOrNull)
            ?: throw BadRequestException("Invalid materialId")
        if (request.text.isBlank()) {
            throw CodedApiException(
                status = HttpStatusCode.UnprocessableEntity,
                errorCode = "book_empty",
                message = "Pasted material text is empty",
            )
        }
        val material = bookReading {
            try {
                materials.paste(
                    styleId = styleId,
                    materialId = materialId.toString(),
                    title = request.title,
                    text = request.text,
                    append = request.append,
                )
            } catch (_: IllegalArgumentException) {
                throw BadRequestException("Invalid pasted material")
            }
        } ?: throw NotFoundException("Distill style not found")
        call.respond(HttpStatusCode.Created, material)
    }

    post("/styles/{id}/materials/activate") {
        val styleId = requirePathParam(call, "id", "style id")
        val request = call.receive<DistillActivateMaterialWebRequest>()
        call.respond(DistillMaterialsWebResponse(materials.activate(styleId, request.materialId)))
    }

    get("/styles/{id}/capacity") {
        val styleId = requirePathParam(call, "id", "style id")
        val modelId = call.request.queryParameters["modelId"]?.takeIf { it.isNotBlank() }
        val providerId = call.request.queryParameters["providerId"]?.takeIf { it.isNotBlank() }
        val selection = if (modelId != null || providerId != null) {
            DistillModelSelection(providerId = providerId, modelId = modelId)
        } else {
            null
        }
        val capacity = services.jobService.capacity(styleId, selection)
            ?: throw NotFoundException("Distill style not found")
        call.respond(capacity)
    }

    post("/materials/{id}/edit") {
        val materialId = requirePathParam(call, "id", "material id")
        val request = call.receive<DistillEditMaterialWebRequest>()
        val result = try {
            materials.edit(materialId, request.baseRevision, request.edit)
        } catch (error: IllegalArgumentException) {
            throw BadRequestException("Invalid material edit")
        }
        respondMaterialResult(call, result)
    }

    post("/materials/{id}/charset") {
        val materialId = requirePathParam(call, "id", "material id")
        val request = call.receive<DistillMaterialCharsetWebRequest>()
        respondMaterialResult(
            call,
            bookReading { materials.changeCharset(materialId, request.baseRevision, request.charset) },
        )
    }

    get("/materials/{id}/text") {
        val materialId = requirePathParam(call, "id", "material id")
        val start = call.request.queryParameters["start"]?.toIntOrNull()?.takeIf { it >= 0 }
            ?: throw BadRequestException("Invalid start")
        val end = call.request.queryParameters["end"]?.toIntOrNull()
            ?.takeIf { it >= start && it - start <= MAX_MATERIAL_TEXT_CHARS }
            ?: throw BadRequestException("Invalid end")
        val text = materials.readText(materialId, start, end) ?: throw NotFoundException("Distill material text not found")
        call.respond(DistillMaterialTextWebResponse(text))
    }

    get("/materials/{id}/search") {
        val materialId = requirePathParam(call, "id", "material id")
        val matches = materials.search(materialId, call.request.queryParameters["q"].orEmpty())
            ?: throw NotFoundException("Distill material text not found")
        call.respond(matches)
    }

    post("/materials/{id}/delete") {
        call.respond(DistillDeleteWebResponse(materials.remove(requirePathParam(call, "id", "material id"))))
    }

    post("/materials/{id}/restore") {
        val materialId = requirePathParam(call, "id", "material id")
        val queryKeepOtherActive = call.request.queryParameters["keepOtherActive"]?.let {
            parseOptionalBooleanParam(call, "keepOtherActive", default = false)
        }
        val body = receiveOptionalJson(call) { JsonObject(emptyMap()) }
        val bodyKeepOtherActive = body["keepOtherActive"]?.takeUnless { it is JsonNull }?.let { raw ->
            (raw as? JsonPrimitive)
                ?.takeIf { !it.isString }
                ?.booleanOrNull
                ?: throw BadRequestException("Invalid keepOtherActive")
        }
        val keepOtherActive = bodyKeepOtherActive ?: queryKeepOtherActive ?: false
        val material = materials.restore(
            materialId = materialId,
            keepOtherActive = keepOtherActive,
        ) ?: throw NotFoundException("Distill material not found")
        call.respond(material)
    }
}

private fun Route.distillMarkdownRoutes(markdown: DistillMarkdownService) {
    get("/materials/{id}/markdown") {
        val materialId = requirePathParam(call, "id", "material id")
        val scope = DistillMarkdownScope.fromWire(call.request.queryParameters["scope"])
            ?: throw BadRequestException("Invalid scope")
        when (val prepared = markdown.prepare(materialId, scope)) {
            is DistillMarkdownPrepareResult.NotFound -> throw NotFoundException("Distill material not found")
            is DistillMarkdownPrepareResult.TextUnavailable -> throw CodedApiException(
                status = HttpStatusCode.Conflict,
                errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE,
                message = "Distill material text is unavailable",
            )
            is DistillMarkdownPrepareResult.EmptySelection -> throw CodedApiException(
                status = HttpStatusCode.BadRequest,
                errorCode = DistillErrorCodes.EMPTY_SELECTION,
                message = "No sections selected for markdown export",
            )
            is DistillMarkdownPrepareResult.Ready -> {
                call.response.header(HttpHeaders.CacheControl, "private, no-store")
                call.response.header("X-Content-Type-Options", "nosniff")
                call.response.header(HttpHeaders.ContentDisposition, prepared.plan.contentDisposition())
                call.respondOutputStream(
                    contentType = ContentType.parse(DistillMarkdownService.CONTENT_TYPE_UTF8),
                ) {
                    markdown.writeTo(prepared.plan, this)
                }
            }
        }
    }
}

private fun Route.distillPdfRoutes(pdf: DistillPdfService) {
    get("/ocr/model") {
        call.respond(HttpStatusCode.OK, pdf.getModelStatus())
    }

    post("/ocr/model/download") {
        call.respond(HttpStatusCode.OK, pdf.startModelDownload())
    }

    post("/ocr/model/cancel") {
        call.respond(HttpStatusCode.OK, pdf.cancelModelDownload())
    }

    route("/materials/{id}/pdf") {
        get {
            val materialId = requirePathParam(call, "id", "material id")
            val state = pdf.getState(materialId)
                ?: throw NotFoundException("Distill PDF material not found")
            call.respond(HttpStatusCode.OK, state)
        }

        get("/pages/{page}") {
            val materialId = requirePathParam(call, "id", "material id")
            val pageNumber = requirePositiveIntParam(call, "page", "page number")
            val detail = pdf.getPage(materialId, pageNumber)
                ?: throw NotFoundException("Distill PDF page not found")
            call.respond(HttpStatusCode.OK, detail)
        }

        get("/pages/{page}/image") {
            val materialId = requirePathParam(call, "id", "material id")
            val pageNumber = requirePositiveIntParam(call, "page", "page number")
            val maxWidth = call.request.queryParameters["maxWidth"]?.let { raw ->
                raw.toIntOrNull()?.takeIf { it in 64..2048 }
                    ?: throw BadRequestException("Invalid maxWidth")
            } ?: 720
            val maxHeight = call.request.queryParameters["maxHeight"]?.let { raw ->
                raw.toIntOrNull()?.takeIf { it in 64..2048 }
                    ?: throw BadRequestException("Invalid maxHeight")
            } ?: 1024
            val format = when (call.request.queryParameters["format"]?.trim()?.lowercase()) {
                null, "", "jpeg", "jpg" -> DistillPdfImageFormat.JPEG
                "webp" -> DistillPdfImageFormat.WEBP
                "png" -> DistillPdfImageFormat.PNG
                else -> throw BadRequestException("Invalid format")
            }
            val quality = call.request.queryParameters["quality"]?.let { raw ->
                raw.toIntOrNull()?.takeIf { it in 1..100 }
                    ?: throw BadRequestException("Invalid quality")
            } ?: 82

            when (val result = pdf.renderPageImage(materialId, pageNumber, maxWidth, maxHeight, format, quality)) {
                is DistillPdfImageResult.Ready -> {
                    call.response.header(HttpHeaders.CacheControl, "private, no-store")
                    call.response.header("X-Content-Type-Options", "nosniff")
                    call.respondBytes(
                        bytes = result.image.bytes,
                        contentType = ContentType.parse(result.image.mimeType),
                        status = HttpStatusCode.OK,
                    )
                }
                is DistillPdfImageResult.OriginalMissing -> throw CodedApiException(
                    status = HttpStatusCode.Conflict,
                    errorCode = DistillPdfErrorCodes.ORIGINAL_MISSING,
                    message = "Original PDF file is unavailable",
                )
                is DistillPdfImageResult.InvalidPage -> throw CodedApiException(
                    status = HttpStatusCode.NotFound,
                    errorCode = DistillPdfErrorCodes.PAGE_NOT_FOUND,
                    message = "PDF page not found",
                )
                is DistillPdfImageResult.Failed -> {
                    val (status, message) = distillPdfErrorStatusAndMessage(result.errorCode)
                    throw CodedApiException(status = status, errorCode = result.errorCode, message = message)
                }
                is DistillPdfImageResult.NotFound -> throw NotFoundException("Distill PDF material not found")
            }
        }

        post("/ocr/start") {
            val materialId = requirePathParam(call, "id", "material id")
            val params = receiveOptionalJson(call) { DistillPdfStartOcrParams() }
            if (params.operationId.isBlank()) throw BadRequestException("Missing operationId")
            when (val result = pdf.startRecognition(materialId, params)) {
                is DistillPdfStartResult.Accepted -> {
                    val status = if (result.started && !result.reusedExisting) {
                        HttpStatusCode.Accepted
                    } else {
                        HttpStatusCode.OK
                    }
                    call.respond(
                        status,
                        DistillPdfStartOcrWebResponse(
                            state = result.state,
                            started = result.started,
                            reusedExisting = result.reusedExisting,
                        ),
                    )
                }
                is DistillPdfStartResult.Rejected -> {
                    val (status, message) = distillPdfErrorStatusAndMessage(result.errorCode)
                    call.respond(
                        status,
                        DistillPdfErrorWebResponse(
                            error = message,
                            code = status.value,
                            errorCode = result.errorCode,
                            state = result.state,
                            model = result.model,
                        ),
                    )
                }
            }
        }

        post("/ocr/pause") {
            val materialId = requirePathParam(call, "id", "material id")
            val params = receiveOptionalJson(call) { DistillPdfControlParams() }
            if (params.operationId.isBlank()) throw BadRequestException("Missing operationId")
            respondPdfControlResult(call, pdf.pauseRecognition(materialId, params))
        }

        post("/ocr/stop") {
            val materialId = requirePathParam(call, "id", "material id")
            val params = receiveOptionalJson(call) { DistillPdfControlParams() }
            if (params.operationId.isBlank()) throw BadRequestException("Missing operationId")
            respondPdfControlResult(call, pdf.stopRecognition(materialId, params))
        }

        post("/pages/{page}/proofread") {
            val materialId = requirePathParam(call, "id", "material id")
            val pageNumber = requirePositiveIntParam(call, "page", "page number")
            val params = call.receive<DistillPdfProofreadParams>()
            if (params.operationId.isBlank()) throw BadRequestException("Missing operationId")
            when (val result = pdf.savePageProofread(materialId, pageNumber, params)) {
                is DistillPdfProofreadResult.Updated -> call.respond(
                    HttpStatusCode.OK,
                    DistillPdfProofreadWebResponse(
                        material = result.material,
                        page = result.page,
                        state = result.state,
                        reusedExisting = result.reusedExisting,
                    ),
                )
                is DistillPdfProofreadResult.Conflict -> {
                    val (_, message) = distillPdfErrorStatusAndMessage(result.errorCode)
                    call.respond(
                        HttpStatusCode.Conflict,
                        DistillPdfErrorWebResponse(
                            error = message,
                            code = HttpStatusCode.Conflict.value,
                            errorCode = result.errorCode,
                            state = result.state,
                            currentMaterial = result.currentMaterial,
                            currentPage = result.currentPage,
                        ),
                    )
                }
                is DistillPdfProofreadResult.Rejected -> {
                    val (status, message) = distillPdfErrorStatusAndMessage(result.errorCode)
                    call.respond(
                        status,
                        DistillPdfErrorWebResponse(
                            error = message,
                            code = status.value,
                            errorCode = result.errorCode,
                        ),
                    )
                }
                is DistillPdfProofreadResult.NotFound -> throw NotFoundException("Distill PDF material not found")
            }
        }

        post("/rebuild") {
            val materialId = requirePathParam(call, "id", "material id")
            val params = receiveOptionalJson(call) { DistillPdfRebuildParams() }
            if (params.operationId.isBlank()) throw BadRequestException("Missing operationId")
            when (val result = pdf.rebuildMaterialText(materialId, params)) {
                is DistillPdfRebuildResult.Updated -> call.respond(
                    HttpStatusCode.OK,
                    DistillPdfRebuildWebResponse(
                        material = result.material,
                        state = result.state,
                        appliedPages = result.appliedPages,
                        changed = true,
                    ),
                )
                is DistillPdfRebuildResult.NoChanges -> call.respond(
                    HttpStatusCode.OK,
                    DistillPdfRebuildWebResponse(
                        material = result.material,
                        state = result.state,
                        appliedPages = 0,
                        changed = false,
                    ),
                )
                is DistillPdfRebuildResult.Conflict -> {
                    val (_, message) = distillPdfErrorStatusAndMessage(result.errorCode)
                    call.respond(
                        HttpStatusCode.Conflict,
                        DistillPdfErrorWebResponse(
                            error = message,
                            code = HttpStatusCode.Conflict.value,
                            errorCode = result.errorCode,
                            state = result.state,
                            currentMaterial = result.currentMaterial,
                        ),
                    )
                }
                is DistillPdfRebuildResult.Rejected -> {
                    val (status, message) = distillPdfErrorStatusAndMessage(result.errorCode)
                    call.respond(
                        status,
                        DistillPdfErrorWebResponse(
                            error = message,
                            code = status.value,
                            errorCode = result.errorCode,
                        ),
                    )
                }
                is DistillPdfRebuildResult.NotFound -> throw NotFoundException("Distill PDF material not found")
            }
        }

        post("/original") {
            val materialId = requirePathParam(call, "id", "material id")
            var baseRevision = call.request.queryParameters["baseRevision"]?.trim()?.toLongOrNull()
            val multipart = call.receiveMultipart(formFieldLimit = Long.MAX_VALUE)
            while (true) {
                val part = multipart.readPart() ?: throw BadRequestException("Missing PDF file")
                try {
                    when (part) {
                        is PartData.FormItem -> if (part.name == "baseRevision") {
                            baseRevision = part.value.trim().toLongOrNull()
                                ?: throw BadRequestException("Invalid baseRevision")
                        }
                        is PartData.FileItem -> {
                            val expectedRevision = baseRevision
                                ?: throw BadRequestException("Missing baseRevision")
                            val result = withContext(Dispatchers.IO) {
                                part.provider().toInputStream().use { input ->
                                    pdf.attachOriginal(materialId, expectedRevision, input)
                                }
                            }
                            when (result) {
                                is DistillPdfAttachOriginalResult.Updated -> call.respond(
                                    HttpStatusCode.OK,
                                    DistillPdfAttachOriginalWebResponse(
                                        material = result.material,
                                        state = result.state,
                                    ),
                                )
                                is DistillPdfAttachOriginalResult.Conflict -> call.respond(
                                    HttpStatusCode.Conflict,
                                    DistillPdfErrorWebResponse(
                                        error = "Distill material changed",
                                        code = HttpStatusCode.Conflict.value,
                                        errorCode = DistillPdfErrorCodes.REVISION_CONFLICT,
                                        currentMaterial = result.currentMaterial,
                                    ),
                                )
                                is DistillPdfAttachOriginalResult.Rejected -> {
                                    val (status, message) = distillPdfErrorStatusAndMessage(result.errorCode)
                                    call.respond(
                                        status,
                                        DistillPdfErrorWebResponse(
                                            error = message,
                                            code = status.value,
                                            errorCode = result.errorCode,
                                        ),
                                    )
                                }
                                is DistillPdfAttachOriginalResult.NotFound ->
                                    throw NotFoundException("Distill PDF material not found")
                            }
                            return@post
                        }
                        else -> Unit
                    }
                } finally {
                    part.dispose()
                }
            }
        }
    }
}

private fun requirePositiveIntParam(call: ApplicationCall, name: String, label: String): Int =
    call.parameters[name]?.toIntOrNull()?.takeIf { it >= 1 }
        ?: throw BadRequestException("Invalid $label")

private suspend fun respondPdfControlResult(
    call: ApplicationCall,
    result: DistillPdfControlResult,
) {
    when (result) {
        is DistillPdfControlResult.Updated -> call.respond(HttpStatusCode.OK, result.state)
        is DistillPdfControlResult.Conflict -> {
            val (_, message) = distillPdfErrorStatusAndMessage(result.errorCode)
            call.respond(
                HttpStatusCode.Conflict,
                DistillPdfErrorWebResponse(
                    error = message,
                    code = HttpStatusCode.Conflict.value,
                    errorCode = result.errorCode,
                    state = result.state,
                ),
            )
        }
        is DistillPdfControlResult.NotFound -> throw NotFoundException("Distill PDF material not found")
    }
}

private fun distillPdfErrorStatusAndMessage(errorCode: String): Pair<HttpStatusCode, String> =
    when (errorCode) {
        DistillPdfErrorCodes.MATERIAL_NOT_FOUND,
        DistillPdfErrorCodes.PAGE_NOT_FOUND,
            -> HttpStatusCode.NotFound to "Distill PDF target not found"
        DistillPdfErrorCodes.NOT_PDF_MATERIAL,
        DistillPdfErrorCodes.INVALID_STATUS,
            -> HttpStatusCode.BadRequest to "Invalid PDF material request"
        DistillPdfErrorCodes.ORIGINAL_INVALID,
        DistillPdfErrorCodes.PDF_ENCRYPTED,
        DistillPdfErrorCodes.PDF_DAMAGED,
            -> HttpStatusCode.UnprocessableEntity to "Cannot read this PDF file"
        DistillPdfErrorCodes.ORIGINAL_MISSING,
        DistillPdfErrorCodes.OCR_MODEL_NOT_INSTALLED,
        DistillPdfErrorCodes.OCR_MODEL_DOWNLOADING,
        DistillPdfErrorCodes.OCR_ALREADY_RUNNING,
        DistillPdfErrorCodes.OCR_NOT_RUNNING,
        DistillPdfErrorCodes.REVISION_CONFLICT,
        DistillPdfErrorCodes.PAGE_REVISION_CONFLICT,
        DistillPdfErrorCodes.PROTECTED_BY_MANUAL_CORRECTION,
        DistillPdfErrorCodes.TEXT_UNAVAILABLE,
            -> HttpStatusCode.Conflict to "Distill PDF state conflict"
        DistillPdfErrorCodes.PAGE_RENDER_FAILED,
        DistillPdfErrorCodes.OCR_FAILED,
            -> HttpStatusCode.InternalServerError to "PDF OCR or rendering failed"
        else -> HttpStatusCode.BadRequest to "Distill PDF request rejected"
    }

private fun Route.distillSelectionRoutes(selection: DistillSelectionService) {
    get("/styles/{id}/selection") {
        val styleId = requirePathParam(call, "id", "style id")
        call.respond(HttpStatusCode.OK, DistillSelectionWorksWebResponse(selection.listWorksForStyle(styleId)))
    }

    post("/styles/{id}/selection/preview") {
        val styleId = requirePathParam(call, "id", "style id")
        val request = normalizeSelectionStartRequest(call.receive<DistillSelectionStartRequest>(), styleId)
        call.respond(HttpStatusCode.OK, selection.preview(request))
    }

    post("/styles/{id}/selection") {
        val styleId = requirePathParam(call, "id", "style id")
        val request = normalizeSelectionStartRequest(call.receive<DistillSelectionStartRequest>(), styleId)
        if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
        respondSelectionStartResult(call, selection.start(request))
    }

    route("/selection") {
        post("/preview") {
            val request = normalizeSelectionStartRequest(call.receive<DistillSelectionStartRequest>(), null)
            call.respond(HttpStatusCode.OK, selection.preview(request))
        }

        post {
            val request = normalizeSelectionStartRequest(call.receive<DistillSelectionStartRequest>(), null)
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            respondSelectionStartResult(call, selection.start(request))
        }

        get("/{id}") {
            val workId = requirePathParam(call, "id", "selection work id")
            val state = selection.getWork(workId)
                ?: throw NotFoundException("Distill selection work not found")
            call.respond(HttpStatusCode.OK, state)
        }

        post("/{id}/review") {
            val workId = requirePathParam(call, "id", "selection work id")
            val action = call.receive<DistillSelectionReviewAction>()
            if (action.operationId.isBlank()) throw BadRequestException("Missing operationId")
            respondSelectionActionResult(call, selection.review(workId, action))
        }

        post("/{id}/pause") {
            val workId = requirePathParam(call, "id", "selection work id")
            val request = receiveOptionalJson(call) { DistillSelectionControlWebRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            respondSelectionActionResult(call, selection.pause(workId, request.expectedSeq, request.operationId))
        }

        post("/{id}/stop") {
            val workId = requirePathParam(call, "id", "selection work id")
            val request = receiveOptionalJson(call) { DistillSelectionControlWebRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            respondSelectionActionResult(call, selection.stop(workId, request.expectedSeq, request.operationId))
        }

        post("/{id}/resume") {
            val workId = requirePathParam(call, "id", "selection work id")
            val request = receiveOptionalJson(call) { DistillSelectionResumeRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            respondSelectionActionResult(call, selection.resume(workId, request))
        }

        post("/{id}/search") {
            val workId = requirePathParam(call, "id", "selection work id")
            val request = call.receive<DistillSelectionUpdateQueryRequest>()
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            respondSelectionActionResult(call, selection.updateQueryAndSearch(workId, request))
        }

        post("/{id}/proceed") {
            val workId = requirePathParam(call, "id", "selection work id")
            val request = receiveOptionalJson(call) { DistillSelectionProceedRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            respondSelectionActionResult(call, selection.proceedWithCurrent(workId, request))
        }

        get("/{id}/reuse") {
            val workId = requirePathParam(call, "id", "selection work id")
            val report = selection.inspectReuse(workId)
                ?: throw NotFoundException("Distill selection work not found")
            call.respond(HttpStatusCode.OK, report)
        }

        post("/{id}/reuse") {
            val workId = requirePathParam(call, "id", "selection work id")
            val request = call.receive<DistillSelectionReuseRequest>()
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            if (request.sourceWorkId.isNotBlank() && request.sourceWorkId != workId) {
                throw BadRequestException("sourceWorkId mismatch")
            }
            validateMaterialRefs(request.materials)
            val normalized = if (request.sourceWorkId.isBlank()) request.copy(sourceWorkId = workId) else request
            respondSelectionStartResult(call, selection.reuse(normalized))
        }

        get("/{id}/candidates/{candidateId}/text") {
            val workId = requirePathParam(call, "id", "selection work id")
            val candidateId = requirePathParam(call, "candidateId", "candidate id")
            val contextChars = call.request.queryParameters["contextChars"]?.let { raw ->
                raw.toIntOrNull()?.takeIf { it in 0..MAX_SELECTION_CONTEXT_CHARS }
                    ?: throw BadRequestException("Invalid contextChars")
            } ?: 0
            val slice = selection.readCandidateText(workId, candidateId, contextChars)
                ?: throw NotFoundException("Distill selection candidate text not found")
            call.respond(HttpStatusCode.OK, slice)
        }

        get("/{id}/materials/{materialId}/text") {
            val workId = requirePathParam(call, "id", "selection work id")
            val materialId = requirePathParam(call, "materialId", "material id")
            val start = call.request.queryParameters["start"]?.toIntOrNull()?.takeIf { it >= 0 }
                ?: throw BadRequestException("Invalid start")
            val end = call.request.queryParameters["end"]?.toIntOrNull()
                ?.takeIf { it >= start && it - start <= MAX_MATERIAL_TEXT_CHARS }
                ?: throw BadRequestException("Invalid end")
            val slice = selection.readAllowedText(workId, materialId, start, end)
                ?: throw NotFoundException("Distill selection material text not found")
            call.respond(HttpStatusCode.OK, slice)
        }
    }
}

private const val MAX_SELECTION_CONTEXT_CHARS = 20_000

private fun normalizeSelectionStartRequest(
    request: DistillSelectionStartRequest,
    pathStyleId: String?,
): DistillSelectionStartRequest {
    val styleId = when {
        pathStyleId == null -> request.styleId.takeIf { it.isNotBlank() }
            ?: throw BadRequestException("Missing styleId")
        request.styleId.isBlank() -> pathStyleId
        request.styleId == pathStyleId -> pathStyleId
        else -> throw BadRequestException("styleId mismatch")
    }
    val materialMode = request.materialMode.trim().lowercase()
    if (materialMode != "combined" && materialMode != "separate" && materialMode != "assigned") {
        throw BadRequestException("Unsupported materialMode")
    }
    validateMaterialRefs(request.materials)
    return request.copy(styleId = styleId, materialMode = materialMode)
}

private fun validateMaterialRefs(materials: List<DistillMaterialRef>) {
    val seen = HashSet<String>(materials.size)
    for (ref in materials) {
        if (ref.id.isBlank()) throw BadRequestException("Invalid material id")
        if (ref.revision < 1L) throw BadRequestException("Invalid material revision")
        if (!seen.add(ref.id)) throw BadRequestException("Duplicate material id")
    }
}

private suspend fun respondSelectionStartResult(
    call: ApplicationCall,
    result: DistillSelectionStartResult,
) {
    when (result) {
        is DistillSelectionStartResult.Accepted -> {
            val status = if (result.reusedExisting) HttpStatusCode.OK else HttpStatusCode.Created
            call.respond(status, result.state)
        }
        is DistillSelectionStartResult.Rejected -> {
            val (status, message) = distillSelectionErrorStatusAndMessage(result.errorCode)
            call.respond(
                status,
                DistillSelectionRejectedWebResponse(
                    error = message,
                    code = status.value,
                    errorCode = result.errorCode,
                    selectorModel = result.selectorModel,
                    distillModel = result.distillModel,
                    activeWorkId = result.activeWorkId,
                    currentStyleRevision = result.currentStyleRevision,
                    currentMaterials = result.currentMaterials,
                ),
            )
        }
    }
}

private suspend fun respondSelectionActionResult(
    call: ApplicationCall,
    result: DistillSelectionActionResult,
) {
    when (result) {
        is DistillSelectionActionResult.Updated -> call.respond(
            HttpStatusCode.OK,
            DistillSelectionActionWebResponse(
                state = result.state,
                reusedExisting = result.reusedExisting,
            ),
        )
        is DistillSelectionActionResult.Conflict -> {
            val (_, message) = distillSelectionErrorStatusAndMessage(result.errorCode)
            call.respond(
                HttpStatusCode.Conflict,
                DistillSelectionRejectedWebResponse(
                    error = message,
                    code = HttpStatusCode.Conflict.value,
                    errorCode = result.errorCode,
                    current = result.current,
                ),
            )
        }
        is DistillSelectionActionResult.Rejected -> {
            val (status, message) = distillSelectionErrorStatusAndMessage(result.errorCode)
            call.respond(
                status,
                DistillSelectionRejectedWebResponse(
                    error = message,
                    code = status.value,
                    errorCode = result.errorCode,
                    current = result.current,
                ),
            )
        }
        is DistillSelectionActionResult.NotFound -> throw NotFoundException("Distill selection work not found")
    }
}

private fun distillSelectionErrorStatusAndMessage(errorCode: String): Pair<HttpStatusCode, String> =
    when (errorCode) {
        DistillSelectionErrorCodes.WORK_NOT_FOUND,
        DistillSelectionErrorCodes.CANDIDATE_NOT_FOUND,
        DistillErrorCodes.STYLE_NOT_FOUND,
            -> HttpStatusCode.NotFound to "Distill selection target not found"
        DistillSelectionErrorCodes.SELECTION_ALREADY_ACTIVE,
        DistillSelectionErrorCodes.SEQ_CONFLICT,
        DistillSelectionErrorCodes.INVALID_STATE,
        DistillSelectionErrorCodes.UNCONFIRMED_STEP_PENDING,
        DistillErrorCodes.STYLE_REVISION_CONFLICT,
        DistillErrorCodes.SOURCE_MISMATCH,
        DistillErrorCodes.OPERATION_CONFLICT,
        DistillErrorCodes.RESTORE_GENERATION_CHANGED,
        DistillErrorCodes.SOURCE_UNAVAILABLE,
        DistillErrorCodes.RANGES_NEED_REVIEW,
            -> HttpStatusCode.Conflict to "Distill selection state conflict"
        DistillErrorCodes.SIWC_PHONE_CHAT_ONLY ->
            HttpStatusCode.Forbidden to "Selected model is limited to phone chat"
        DistillErrorCodes.SPEND_LIMIT_REACHED ->
            HttpStatusCode.TooManyRequests to "Provider spend limit reached"
        DistillSelectionErrorCodes.EMPTY_QUERY,
        DistillSelectionErrorCodes.INVALID_MATERIAL_MODE,
        DistillSelectionErrorCodes.RANGE_OUTSIDE_ALLOWED,
        DistillSelectionErrorCodes.NO_USABLE_TEXT,
        DistillErrorCodes.EMPTY_SOURCE,
        DistillErrorCodes.EMPTY_SELECTION,
        DistillErrorCodes.NO_TARGET_BLOCKS,
        DistillErrorCodes.NO_MODEL,
        DistillErrorCodes.MODEL_UNAVAILABLE,
        DistillErrorCodes.PROVIDER_DISABLED,
            -> HttpStatusCode.BadRequest to "Distill selection request cannot proceed"
        else -> HttpStatusCode.BadRequest to "Distill selection request rejected"
    }

private fun Route.distillRefineRoutes(refine: DistillRefineService) {
    route("/refine") {
        post("/estimate") {
            val params = call.receive<DistillRefineEstimateParams>()
            if (params.styleId.isBlank()) throw BadRequestException("Missing styleId")
            if (params.materialId.isBlank()) throw BadRequestException("Missing materialId")
            val estimate = refine.estimate(params)
                ?: throw NotFoundException("Distill material not found")
            call.respond(HttpStatusCode.OK, estimate)
        }

        post {
            val params = call.receive<DistillRefineStartParams>()
            if (params.operationId.isBlank()) throw BadRequestException("Missing operationId")
            if (params.styleId.isBlank()) throw BadRequestException("Missing styleId")
            if (params.materialId.isBlank()) throw BadRequestException("Missing materialId")
            when (val result = refine.start(params)) {
                is DistillRefineStartResult.Accepted -> {
                    val status = if (result.reusedExisting) HttpStatusCode.OK else HttpStatusCode.Created
                    call.respond(status, result.work)
                }
                is DistillRefineStartResult.Rejected -> {
                    val (status, message) = distillRefineErrorStatusAndMessage(result.errorCode)
                    call.respond(
                        status,
                        DistillRefineRejectedWebResponse(
                            error = message,
                            code = status.value,
                            errorCode = result.errorCode,
                            selectionSnapshot = result.selectionSnapshot,
                            activeWork = result.activeWork,
                            currentMaterialRevision = result.currentMaterialRevision,
                        ),
                    )
                }
            }
        }

        get {
            val styleId = call.request.queryParameters["styleId"]?.takeIf { it.isNotBlank() }
                ?: throw BadRequestException("Missing styleId")
            val materialId = call.request.queryParameters["materialId"]?.takeIf { it.isNotBlank() }
            val includeItems = parseOptionalBooleanParam(call, "includeItems", default = false)
            call.respond(
                HttpStatusCode.OK,
                DistillRefineWorksWebResponse(refine.list(styleId, materialId, includeItems)),
            )
        }

        get("/{id}") {
            val workId = requirePathParam(call, "id", "refine work id")
            val includeItems = parseOptionalBooleanParam(call, "includeItems", default = true)
            val work = refine.get(workId, includeItems)
                ?: throw NotFoundException("Distill refine work not found")
            call.respond(HttpStatusCode.OK, work)
        }

        post("/{id}/pause") {
            val workId = requirePathParam(call, "id", "refine work id")
            val params = receiveOptionalJson(call) { DistillRefineControlParams() }
            if (params.operationId.isBlank()) throw BadRequestException("Missing operationId")
            respondRefineActionResult(call, refine.pause(workId, params))
        }

        post("/{id}/stop") {
            val workId = requirePathParam(call, "id", "refine work id")
            val params = receiveOptionalJson(call) { DistillRefineControlParams() }
            if (params.operationId.isBlank()) throw BadRequestException("Missing operationId")
            respondRefineActionResult(call, refine.stop(workId, params))
        }

        post("/{id}/resume") {
            val workId = requirePathParam(call, "id", "refine work id")
            val params = receiveOptionalJson(call) { DistillRefineResumeParams() }
            if (params.operationId.isBlank()) throw BadRequestException("Missing operationId")
            respondRefineActionResult(call, refine.resume(workId, params))
        }

        post("/{id}/item") {
            val workId = requirePathParam(call, "id", "refine work id")
            val params = call.receive<DistillRefineItemActionParams>()
            if (params.operationId.isBlank()) throw BadRequestException("Missing operationId")
            if (params.itemId.isBlank()) throw BadRequestException("Missing itemId")
            respondRefineActionResult(call, refine.applyItem(workId, params))
        }

        post("/{id}/bulk") {
            val workId = requirePathParam(call, "id", "refine work id")
            val params = call.receive<DistillRefineBulkActionParams>()
            if (params.operationId.isBlank()) throw BadRequestException("Missing operationId")
            respondRefineActionResult(call, refine.applyAll(workId, params))
        }

        post("/{id}/restore") {
            val workId = requirePathParam(call, "id", "refine work id")
            val params = receiveOptionalJson(call) { DistillRefineRestoreParams() }
            if (params.operationId.isBlank()) throw BadRequestException("Missing operationId")
            respondRefineActionResult(call, refine.restoreOriginal(workId, params))
        }
    }
}

private fun Route.distillSessionRoutes(
    service: DistillSessionService,
    repository: DistillRepository,
    trialService: DistillTrialService?,
) {
    route("/sessions") {
        get("/client-context") {
            call.respondSession { service.clientContext() }
        }

        get("/method-status") {
            call.respondSession(service) { service.methodStatus() }
        }

        get("/presentation") {
            val lang = call.request.queryParameters["lang"] ?: "en-US"
            call.respondSession(service) { service.presentation(lang) }
        }

        get {
            val method = call.request.queryParameters["method"]?.trim()?.takeIf { it.isNotEmpty() }
            val cursor = call.request.queryParameters["cursor"]?.trim()?.takeIf { it.isNotEmpty() }
            val deleted = parseOptionalBooleanParam(call, "deleted", false)
            call.respondSession(service) { service.library(method, cursor, deleted) }
        }

        post {
            val cmd = call.receive<ForgeCommand>()
            call.respondSession(service) { service.mutate(null, "create", cmd) }
        }

        get("/tasks") {
            val trial = trialService ?: throw NotFoundException("Trial service unavailable")
            call.respondSession(service) { trial.publicTasks() }
        }

        get("/operations/{operationId}") {
            val operationId = requirePathParam(call, "operationId", "operation id")
            val expectedGeneration = call.request.queryParameters["restoreGeneration"]
            call.respondSession(service) {
                if (expectedGeneration != null && expectedGeneration != repository.currentRestoreGeneration()) {
                    throw ForgeFailure(DistillErrorCodes.RESTORE_GENERATION_CHANGED, HttpStatusCode.Conflict.value)
                }
                service.operation(operationId)
                    ?: throw ForgeFailure("operation_not_found", HttpStatusCode.NotFound.value)
            }
        }

        route("/{id}") {
            get {
                val id = requirePathParam(call, "id", "session id")
                call.respondSession(service) { service.get(id) }
            }

            get("/steps") {
                val id = requirePathParam(call, "id", "session id")
                val afterSeq = parseOptionalNonNegativeLongParam(call, "afterSeq", 0L)
                val running = parseOptionalBooleanParam(call, "includeRunning", false)
                call.respondSession(service) { service.steps(id, afterSeq, running) }
            }

            get("/steps/{stepId}/live") {
                val id = requirePathParam(call, "id", "session id")
                val stepId = requirePathParam(call, "stepId", "step id")
                val runId = call.request.queryParameters["runId"] ?: throw BadRequestException("Missing runId")
                val generation = call.request.queryParameters["restoreGeneration"]
                    ?: throw BadRequestException("Missing restoreGeneration")
                call.respondSession(service) { service.liveTail(id, runId, stepId, generation) }
            }

            post("/project") {
                val id = requirePathParam(call, "id", "session id")
                val request = call.receive<ForgeProjectionRequest>()
                call.respondSession(service) { service.projectResult(id, request) }
            }

            post("/save-visible") {
                val id = requirePathParam(call, "id", "session id")
                val request = call.receive<ForgeProjectionRequest>()
                call.respondSession(service) { service.saveVisible(id, request) }
            }

            post("/analysis-freshness") {
                val id = requirePathParam(call, "id", "session id")
                val cmd = call.receive<ForgeCommand>()
                call.respondSession(service) { service.analysisFreshness(id, cmd) }
            }

            get("/steps/{stepId}") {
                val id = requirePathParam(call, "id", "session id")
                val stepId = requirePathParam(call, "stepId", "step id")
                val start = parseOptionalIntParam(call, "start", 0)
                val defaultEnd = if (start <= 0) {
                    65536
                } else {
                    (start.toLong() + 65536L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                }
                val end = parseOptionalIntParam(call, "end", defaultEnd)
                call.respondSession(service) { service.step(id, stepId, start, end) }
            }

            post("/draft") {
                val id = requirePathParam(call, "id", "session id")
                val cmd = call.receive<ForgeCommand>()
                call.respondSession(service) { service.mutate(id, "draft", cmd) }
            }

            post("/materials") {
                val id = requirePathParam(call, "id", "session id")
                val cmd = call.receive<ForgeCommand>()
                call.respondSession(service) { service.mutate(id, "materials", cmd) }
            }

            post("/preview") {
                val id = requirePathParam(call, "id", "session id")
                val cmd = call.receive<ForgeCommand>()
                call.respondSession(service) { service.preview(id, cmd) }
            }

            post("/runs") {
                val id = requirePathParam(call, "id", "session id")
                val cmd = call.receive<ForgeCommand>()
                call.respondSession(service) { service.mutate(id, "runs", cmd) }
            }

            post("/runs/{runId}/stop") {
                val id = requirePathParam(call, "id", "session id")
                val runId = requirePathParam(call, "runId", "run id")
                val cmd = call.receive<ForgeCommand>()
                call.respondSession(service) { service.mutate(id, "stop", cmd, runId) }
            }

            post("/runs/{runId}/retry") {
                val id = requirePathParam(call, "id", "session id")
                val runId = requirePathParam(call, "runId", "run id")
                val cmd = call.receive<ForgeCommand>()
                // 旧网页的空列表明确表示整轮重试。新版只有点选过的部分结果才允许补做。
                val legacyRetryAll = call.request.headers["X-Forge-Instance"] == null
                call.respondSession(service) { service.mutate(id, "retry", cmd, runId, legacyRetryAll) }
            }

            post("/save-style") {
                val id = requirePathParam(call, "id", "session id")
                val cmd = call.receive<ForgeCommand>()
                call.respondSession(service) { service.mutate(id, "save-style", cmd) }
            }

            post("/transfer") {
                val id = requirePathParam(call, "id", "session id")
                val cmd = call.receive<ForgeCommand>()
                call.respondSession(service) { service.mutate(id, "transfer", cmd) }
            }

            post("/discard") {
                val id = requirePathParam(call, "id", "session id")
                val cmd = call.receive<ForgeCommand>()
                call.respondSession(service) { service.mutate(id, "discard", cmd) }
            }

            post("/restore") {
                val id = requirePathParam(call, "id", "session id")
                val cmd = call.receive<ForgeCommand>()
                call.respondSession(service) { service.mutate(id, "restore", cmd) }
            }
        }
    }
}

private fun parseOptionalNonNegativeLongParam(call: ApplicationCall, name: String, default: Long): Long {
    val raw = call.request.queryParameters[name]?.trim()
    if (raw.isNullOrEmpty()) return default
    return raw.toLongOrNull()?.takeIf { it >= 0L }
        ?: throw CodedApiException(HttpStatusCode.BadRequest, "forge_invalid_range", "Invalid $name")
}

private fun parseOptionalIntParam(call: ApplicationCall, name: String, default: Int): Int {
    val raw = call.request.queryParameters[name]?.trim()
    if (raw.isNullOrEmpty()) return default
    return raw.toIntOrNull()
        ?: throw CodedApiException(HttpStatusCode.BadRequest, "forge_invalid_range", "Invalid $name")
}

private suspend inline fun <reified T : Any> ApplicationCall.respondSession(
    service: DistillSessionService? = null,
    block: () -> T,
) {
    response.header(HttpHeaders.CacheControl, "no-store")
    val response = try {
        service?.requireInstance(request.headers["X-Forge-Instance"])
        block()
    } catch (failure: ForgeFailure) {
        val status = if (failure.status in 400..599) {
            HttpStatusCode.fromValue(failure.status)
        } else {
            HttpStatusCode.BadRequest
        }
        val code = failure.code.substringBefore(':').ifBlank { "forge_error" }
        throw CodedApiException(status, code, code)
    } catch (failure: TrialFailure) {
        val status = when (failure.code) {
            "trial_not_found", "trial_round_missing", "trial_version_missing", "trial_candidate_missing",
            DistillErrorCodes.STYLE_NOT_FOUND,
                -> HttpStatusCode.NotFound
            "trial_revision_conflict", "trial_busy", "trial_preview_expired", "trial_model_changed",
            "trial_note_mismatch", "trial_candidate_mismatch", DistillErrorCodes.OPERATION_CONFLICT,
            DistillErrorCodes.RESTORE_GENERATION_CHANGED, DistillErrorCodes.UNCONFIRMED_RESULT,
                -> HttpStatusCode.Conflict
            DistillErrorCodes.SIWC_PHONE_CHAT_ONLY -> HttpStatusCode.Forbidden
            DistillErrorCodes.SPEND_LIMIT_REACHED -> HttpStatusCode.TooManyRequests
            else -> HttpStatusCode.BadRequest
        }
        val code = failure.code.ifBlank { "trial_error" }
        throw CodedApiException(status, code, code)
    }
    respond(HttpStatusCode.OK, response)
}

private fun parseOptionalBooleanParam(call: ApplicationCall, name: String, default: Boolean): Boolean =
    when (call.request.queryParameters[name]?.trim()?.lowercase()) {
        null, "" -> default
        "true" -> true
        "false" -> false
        else -> throw BadRequestException("Invalid $name")
    }

private suspend fun respondRefineActionResult(
    call: ApplicationCall,
    result: DistillRefineActionResult,
) {
    when (result) {
        is DistillRefineActionResult.Updated -> call.respond(
            HttpStatusCode.OK,
            DistillRefineActionWebResponse(
                work = result.work,
                material = result.material,
                reusedExisting = result.reusedExisting,
            ),
        )
        is DistillRefineActionResult.Conflict -> {
            val (_, message) = distillRefineErrorStatusAndMessage(result.errorCode)
            call.respond(
                HttpStatusCode.Conflict,
                DistillRefineRejectedWebResponse(
                    error = message,
                    code = HttpStatusCode.Conflict.value,
                    errorCode = result.errorCode,
                    work = result.work,
                    currentMaterial = result.currentMaterial,
                    currentMaterialRevision = result.currentMaterial?.revision,
                    hasSubsequentEdits = result.hasSubsequentEdits,
                ),
            )
        }
        is DistillRefineActionResult.Rejected -> {
            val (status, message) = distillRefineErrorStatusAndMessage(result.errorCode)
            call.respond(
                status,
                DistillRefineRejectedWebResponse(
                    error = message,
                    code = status.value,
                    errorCode = result.errorCode,
                    selectionSnapshot = result.selectionSnapshot,
                    work = result.work,
                ),
            )
        }
        is DistillRefineActionResult.NotFound -> throw NotFoundException("Distill refine work not found")
    }
}

private fun distillRefineErrorStatusAndMessage(errorCode: String): Pair<HttpStatusCode, String> =
    when (errorCode) {
        DistillRefineErrorCodes.MATERIAL_NOT_FOUND,
        DistillRefineErrorCodes.WORK_NOT_FOUND,
        DistillRefineErrorCodes.ITEM_NOT_FOUND,
        DistillErrorCodes.STYLE_NOT_FOUND,
            -> HttpStatusCode.NotFound to "Distill refine target not found"
        DistillRefineErrorCodes.SEQ_CONFLICT,
        DistillRefineErrorCodes.MATERIAL_REVISION_CONFLICT,
        DistillRefineErrorCodes.SUBSEQUENT_EDITS_CONFLICT,
        DistillRefineErrorCodes.WORK_ALREADY_COMPLETED,
        DistillRefineErrorCodes.WORK_ACTIVE,
        DistillErrorCodes.OPERATION_CONFLICT,
        DistillErrorCodes.RESTORE_GENERATION_CHANGED,
        DistillErrorCodes.BATCH_UNCONFIRMED,
        DistillErrorCodes.SOURCE_UNAVAILABLE,
            -> HttpStatusCode.Conflict to "Distill refine state conflict"
        DistillErrorCodes.SIWC_PHONE_CHAT_ONLY ->
            HttpStatusCode.Forbidden to "Selected model is limited to phone chat"
        DistillErrorCodes.SPEND_LIMIT_REACHED ->
            HttpStatusCode.TooManyRequests to "Provider spend limit reached"
        DistillRefineErrorCodes.NOTHING_TO_REFINE,
        DistillRefineErrorCodes.NOTHING_TO_RESTORE,
        DistillErrorCodes.NO_MODEL,
        DistillErrorCodes.MODEL_UNAVAILABLE,
        DistillErrorCodes.PROVIDER_DISABLED,
            -> HttpStatusCode.BadRequest to "Distill refine request cannot proceed"
        else -> HttpStatusCode.BadRequest to "Distill refine request rejected"
    }

private const val MAX_MATERIAL_TEXT_CHARS = 200_000

private suspend fun respondMaterialResult(call: ApplicationCall, result: DistillMaterialResult) = when (result) {
    is DistillMaterialResult.Updated -> call.respond(result.material)
    is DistillMaterialResult.Conflict -> call.respond(
        HttpStatusCode.Conflict,
        DistillMaterialConflictWebResponse(
            error = "Distill material changed",
            code = HttpStatusCode.Conflict.value,
            errorCode = "material_conflict",
            current = result.current,
        ),
    )
    DistillMaterialResult.NotFound -> throw NotFoundException("Distill material not found")
}

private inline fun <T> bookReading(block: () -> T): T = try {
    block()
} catch (error: BookReadException) {
    throw CodedApiException(
        status = HttpStatusCode.UnprocessableEntity,
        errorCode = when (error.failure) {
            BookReadFailure.UNSUPPORTED -> "book_unsupported"
            BookReadFailure.ENCRYPTED -> "book_encrypted"
            BookReadFailure.TOO_LARGE -> "book_too_large"
            BookReadFailure.DAMAGED -> "book_damaged"
            BookReadFailure.EMPTY -> "book_empty"
        },
        message = "Cannot read this book",
    )
}

private fun requirePathParam(call: ApplicationCall, name: String, label: String): String =
    call.parameters[name]?.takeIf { it.isNotBlank() }
        ?: throw BadRequestException("Missing $label")

private suspend inline fun <reified T> receiveOptionalJson(
    call: ApplicationCall,
    default: () -> T,
): T {
    val raw = call.receiveText()
    if (raw.isBlank()) return default()
    return try {
        JsonInstant.decodeFromString<T>(raw)
    } catch (_: Exception) {
        throw BadRequestException("Invalid request payload")
    }
}

private fun parseLibraryQuery(call: ApplicationCall): DistillLibraryQuery {
    val params = call.request.queryParameters
    val searchQuery = params["q"] ?: params["search"] ?: params["searchQuery"] ?: ""
    val tag = params["tag"]?.takeIf { it.isNotBlank() }
    val favoriteOnly = (params["favorite"] ?: params["favoriteOnly"]).equals("true", ignoreCase = true)
    val blockKeyFilter = (params["blockKey"] ?: params["blockKeyFilter"])?.takeIf { it.isNotBlank() }
    val blockTitleFilter = (params["blockTitle"] ?: params["blockTitleFilter"])?.takeIf { it.isNotBlank() }
    val sortBy = when ((params["sortBy"] ?: params["sort"])?.trim()?.lowercase()) {
        "manual_order" -> DistillLibrarySort.MANUAL_ORDER
        "created_desc" -> DistillLibrarySort.CREATED_DESC
        "name_asc" -> DistillLibrarySort.NAME_ASC
        else -> DistillLibrarySort.RECENTLY_UPDATED
    }
    return DistillLibraryQuery(
        searchQuery = searchQuery,
        tag = tag,
        favoriteOnly = favoriteOnly,
        blockKeyFilter = blockKeyFilter,
        blockTitleFilter = blockTitleFilter,
        sortBy = sortBy,
    )
}

private suspend fun loadStylesResponse(
    services: WebDistillServices,
    query: DistillLibraryQuery = DistillLibraryQuery(),
): DistillStylesWebResponse {
    val activeJobs = services.jobService.listAttentionJobs()
    val liveByStyle = LinkedHashMap<String, DistillJobBrief>(activeJobs.size)
    for (brief in activeJobs) {
        val prev = liveByStyle[brief.styleId]
        if (prev == null || isNewerJobBrief(brief, prev)) {
            liveByStyle[brief.styleId] = brief
        }
    }
    val styles = services.repository.listLibrary(query).map { summary ->
        val live = liveByStyle[summary.id]
        when {
            live == null -> summary
            summary.activeJob == null -> summary.copy(activeJob = live)
            live.jobId == summary.activeJob.jobId && isNewerJobBrief(live, summary.activeJob) ->
                summary.copy(activeJob = live)
            live.jobId != summary.activeJob.jobId && live.updatedAt >= summary.activeJob.updatedAt ->
                summary.copy(activeJob = live)
            else -> summary
        }
    }
    return DistillStylesWebResponse(styles = styles, activeJobs = activeJobs)
}

private fun isNewerJobBrief(candidate: DistillJobBrief, current: DistillJobBrief): Boolean {
    if (candidate.jobId == current.jobId) {
        return candidate.attempt > current.attempt ||
            (candidate.attempt == current.attempt && candidate.seq >= current.seq)
    }
    return candidate.updatedAt >= current.updatedAt
}

private suspend fun resolveTemplateForWeb(
    services: WebDistillServices,
    templateId: String?,
    fallbackSnapshot: DistillTemplate? = null,
): DistillTemplate {
    val builtIns = services.templateLoader.loadBuiltIns()
    if (!templateId.isNullOrBlank()) {
        builtIns.findById(templateId)?.let { return it }
        services.repository.getUserTemplate(templateId)?.let { return it }
        fallbackSnapshot?.takeIf { it.id == templateId }?.let { return it }
    }
    fallbackSnapshot?.let { return it }
    val defaultId = services.repository.getConfig().defaultTemplateId
    builtIns.findById(defaultId)?.let { return it }
    services.repository.getUserTemplate(defaultId)?.let { return it }
    return builtIns.brief
}

private fun isBuiltInTemplateId(id: String): Boolean =
    DistillTemplate.isBuiltInId(id)

private fun DistillStyleUpdateResult.appliedField(field: String): Boolean = when (this) {
    is DistillStyleUpdateResult.Applied -> field in appliedFields
    is DistillStyleUpdateResult.PartialConflict -> field in appliedFields
    is DistillStyleUpdateResult.NotFound -> false
}

private suspend fun respondRevisionConflict(
    call: ApplicationCall,
    conflict: DistillRevisionConflictException,
    message: String,
) {
    call.respond(
        HttpStatusCode.Conflict,
        DistillRevisionConflictWebResponse(
            error = message,
            code = HttpStatusCode.Conflict.value,
            errorCode = DistillErrorCodes.STYLE_REVISION_CONFLICT,
            styleId = conflict.styleId,
            operation = conflict.operation,
            expectedRevision = conflict.expectedRevision,
            currentRevision = conflict.currentRevision,
            currentStyleRevision = conflict.currentRevision,
            currentStyle = conflict.currentStyle,
            conflictedBlockIds = conflict.conflictedBlockIds,
        ),
    )
}

private fun toStartJobParams(request: DistillStartJobWebRequest): DistillStartJobParams {
    if (request.styleId.isBlank()) throw BadRequestException("Missing styleId")
    val batch = request.batchOptions
    val limits = listOfNotNull(batch.tokensPerBatch, batch.chaptersPerBatch)
    if (batch.mode == DistillBatchMode.MANUAL && (limits.isEmpty() || limits.any { it <= 0 })) {
        throw BadRequestException("Manual batching needs a positive limit")
    }
    val materialMode = request.materialMode.trim().lowercase().ifEmpty { "combined" }
    if (materialMode != "combined" && materialMode != "assigned") {
        throw CodedApiException(
            status = HttpStatusCode.BadRequest,
            errorCode = DistillErrorCodes.INVALID_MATERIAL_MODE,
            message = "Unsupported materialMode",
        )
    }
    val materials = request.materials
    if (materials != null) {
        validateMaterialRefs(materials)
    }
    return DistillStartJobParams(
        operationId = request.operationId,
        styleId = request.styleId,
        scopeMode = request.extractScopeMode,
        selectionOverride = request.selection,
        targetMode = request.extractTargetMode,
        selectedBlockIds = request.selectedBlockIds,
        templateIdOverride = request.templateId,
        templateOverride = request.templateSnapshot,
        outputFormatOverride = request.outputFormatOverride,
        blockOverrides = request.blockOverrides,
        supplementOverride = request.supplementText,
        modelOverride = request.modelConfig,
        retryOfJobId = null,
        baseRevision = request.baseRevision,
        sourceId = request.sourceId,
        sourceVersion = request.sourceVersion,
        sourceText = request.sourceText,
        batchOptions = request.batchOptions,
        materials = materials,
        materialMode = materialMode,
        selectionWorkId = request.selectionWorkId?.takeIf { it.isNotBlank() },
    )
}

private fun toRejectedWebResponse(
    result: DistillJobStartResult.Rejected,
): DistillJobRejectedWebResponse {
    val (status, message) = distillJobRejectedStatusAndMessage(result.errorCode)
    return DistillJobRejectedWebResponse(
        error = message,
        code = status.value,
        errorCode = result.errorCode,
        selectionSnapshot = result.selectionSnapshot,
        activeJob = result.activeJob,
        currentStyleRevision = result.currentStyleRevision,
        currentSourceId = result.currentSourceId,
        currentSourceVersion = result.currentSourceVersion,
    )
}

private suspend fun respondJobStartResult(
    call: ApplicationCall,
    result: DistillJobStartResult,
) {
    when (result) {
        is DistillJobStartResult.Accepted -> {
            val status = if (result.reusedExisting) HttpStatusCode.OK else HttpStatusCode.Created
            call.respond(status, result.snapshot.forWeb())
        }
        is DistillJobStartResult.Rejected -> {
            val payload = toRejectedWebResponse(result)
            call.respond(HttpStatusCode.fromValue(payload.code), payload)
        }
    }
}

private fun distillJobRejectedStatusAndMessage(errorCode: String): Pair<HttpStatusCode, String> =
    when (errorCode) {
        DistillErrorCodes.STYLE_NOT_FOUND -> HttpStatusCode.NotFound to "Distill style not found"
        DistillErrorCodes.JOB_NOT_FOUND -> HttpStatusCode.NotFound to "Distill job not found"
        DistillErrorCodes.STYLE_REVISION_CONFLICT ->
            HttpStatusCode.Conflict to "Distill style changed before job start"
        DistillErrorCodes.SOURCE_MISMATCH ->
            HttpStatusCode.Conflict to "Distill source changed before job start"
        DistillErrorCodes.JOB_ALREADY_ACTIVE ->
            HttpStatusCode.Conflict to "Another distill job is already active for this style"
        DistillErrorCodes.OPERATION_CONFLICT ->
            HttpStatusCode.Conflict to "Distill job operation conflicts with an existing request"
        DistillErrorCodes.RESTORE_GENERATION_CHANGED ->
            HttpStatusCode.Conflict to "Storage restore generation changed; refresh and retry"
        DistillErrorCodes.SIWC_PHONE_CHAT_ONLY ->
            HttpStatusCode.Forbidden to "Selected model is limited to phone chat"
        DistillErrorCodes.SPEND_LIMIT_REACHED ->
            HttpStatusCode.TooManyRequests to "Provider spend limit reached"
        DistillErrorCodes.NO_MODEL,
        DistillErrorCodes.MODEL_UNAVAILABLE,
        DistillErrorCodes.PROVIDER_DISABLED,
            -> HttpStatusCode.BadRequest to "Selected model is unavailable"
        DistillErrorCodes.BATCH_UNCONFIRMED ->
            HttpStatusCode.Conflict to "Some batches may already have been processed"
        DistillErrorCodes.SOURCE_UNAVAILABLE ->
            HttpStatusCode.Conflict to "Distill source text is no longer on this device"
        DistillErrorCodes.RANGES_NEED_REVIEW ->
            HttpStatusCode.Conflict to "Material sample or excluded ranges need review before starting"
        DistillErrorCodes.SELECTION_WORK_INVALID ->
            HttpStatusCode.Conflict to "Selection work is missing, belongs to another style, or is not confirmed"
        DistillErrorCodes.INVALID_MATERIAL_MODE ->
            HttpStatusCode.BadRequest to "Unsupported materialMode"
        DistillErrorCodes.EMPTY_SOURCE,
        DistillErrorCodes.EMPTY_SELECTION,
        DistillErrorCodes.NO_TARGET_BLOCKS,
            -> HttpStatusCode.BadRequest to "Distill job input is incomplete"
        else -> HttpStatusCode.BadRequest to "Distill job rejected"
    }

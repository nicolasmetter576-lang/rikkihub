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
import kotlinx.serialization.json.JsonObject
import me.rerere.document.book.BookReadException
import me.rerere.document.book.BookReadFailure
import me.rerere.rikkihub.data.distill.DistillAdoptCandidateRequest
import me.rerere.rikkihub.data.distill.DistillAdoptResult
import me.rerere.rikkihub.data.distill.DistillBatchMode
import me.rerere.rikkihub.data.distill.DistillConfigUpdateResult
import me.rerere.rikkihub.data.distill.DistillCoverFiles
import me.rerere.rikkihub.data.distill.DistillCoverStore
import me.rerere.rikkihub.data.distill.DistillCreateStyleRequest
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillExtractScopeMode
import me.rerere.rikkihub.data.distill.DistillExtractTargetMode
import me.rerere.rikkihub.data.distill.DistillFinalizeResult
import me.rerere.rikkihub.data.distill.DistillJobBrief
import me.rerere.rikkihub.data.distill.DistillJobControlResult
import me.rerere.rikkihub.data.distill.DistillJobService
import me.rerere.rikkihub.data.distill.DistillJobStartResult
import me.rerere.rikkihub.data.distill.DistillLibraryQuery
import me.rerere.rikkihub.data.distill.DistillLibrarySort
import me.rerere.rikkihub.data.distill.DistillMaterialResult
import me.rerere.rikkihub.data.distill.DistillMaterialService
import me.rerere.rikkihub.data.distill.DistillMergeApplyRequest
import me.rerere.rikkihub.data.distill.DistillMergePreviewRequest
import me.rerere.rikkihub.data.distill.DistillMergePreviewResult
import me.rerere.rikkihub.data.distill.DistillMergeService
import me.rerere.rikkihub.data.distill.DistillMergeUndoRequest
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillPrompt
import me.rerere.rikkihub.data.distill.DistillPromptRequest
import me.rerere.rikkihub.data.distill.DistillRepository
import me.rerere.rikkihub.data.distill.DistillRestoreResult
import me.rerere.rikkihub.data.distill.DistillRetryJobParams
import me.rerere.rikkihub.data.distill.DistillRevisionConflictException
import me.rerere.rikkihub.data.distill.DistillStartJobParams
import me.rerere.rikkihub.data.distill.DistillStyleAlreadyExistsException
import me.rerere.rikkihub.data.distill.DistillStyleUpdateRequest
import me.rerere.rikkihub.data.distill.DistillStyleUpdateResult
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTemplateLoader
import me.rerere.rikkihub.data.distill.DistillTemplateSaveRequest
import me.rerere.rikkihub.data.distill.DistillTemplateSaveResult
import me.rerere.rikkihub.data.distill.DistillTier
import me.rerere.rikkihub.data.distill.InvalidDistillCoverException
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
)

/**
 * Mounted under `/api` inside `installWebSettingsRoutes` so both auth modes
 * (`WEB_OPEN_PROVIDER` and `WEB_JWT_PROVIDER`) and `installWebApiBoundary` cover every endpoint.
 */
fun Route.distillRoutes(services: WebDistillServices) {
    route("/distill") {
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

        distillMaterialRoutes(services)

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
            val result = services.repository.softDeleteStyle(
                styleId = styleId,
                operationId = request.operationId,
            )
            call.respond(HttpStatusCode.OK, result)
        }

        post("/styles/{id}/restore") {
            val styleId = requirePathParam(call, "id", "style id")
            val request = receiveOptionalJson(call) { DistillRestoreStyleWebRequest() }
            if (request.operationId.isBlank()) throw BadRequestException("Missing operationId")
            val restored = services.repository.restoreSoftDeletedStyle(
                styleId = styleId,
                operationId = request.operationId,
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
                                        part.provider().toInputStream().use { input ->
                                            services.coverStore.saveCoverFromStream(
                                                input = input,
                                                ownerPin = ownerPin,
                                            )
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
                    styleId = styleId,
                    blockIds = request.blockIds,
                    name = request.name.orEmpty(),
                    operationId = request.operationId,
                    baseRevision = request.baseRevision,
                    baseBlockRevisions = request.baseBlockRevisions,
                )
                call.respond<DistillFinalizeResult>(HttpStatusCode.OK, result)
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
            } catch (conflict: DistillRevisionConflictException) {
                respondRevisionConflict(call, conflict, "Style changed before undoing finalization")
            }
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
            val result: DistillAdoptResult = services.repository.adoptCandidate(
                request.copy(styleId = styleId, candidateId = candidateId),
            )
            call.respond<DistillAdoptResult>(HttpStatusCode.OK, result)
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
                            selectedBlockIds = selectedIds,
                            generalPromptOverride = request.generalPromptOverride,
                            outputFormatOverride = request.outputFormatOverride ?: styleDetail?.outputFormat,
                            blockOverrides = request.blockOverrides,
                            customInstruction = request.supplementText
                                ?: styleDetail?.supplementText.orEmpty(),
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
                if (request.styleId.isBlank()) throw BadRequestException("Missing styleId")
                val batch = request.batchOptions
                val limits = listOfNotNull(batch.tokensPerBatch, batch.chaptersPerBatch)
                if (batch.mode == DistillBatchMode.MANUAL && (limits.isEmpty() || limits.any { it <= 0 })) {
                    throw BadRequestException("Manual batching needs a positive limit")
                }
                services.jobService.start(
                    DistillStartJobParams(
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
                    ),
                )
            }
            respondJobStartResult(call, result)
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
        val multipart = call.receiveMultipart(formFieldLimit = Long.MAX_VALUE)
        while (true) {
            val part = multipart.readPart() ?: throw BadRequestException("Missing book file")
            try {
                if (part !is PartData.FileItem) continue
                val material = bookReading {
                    part.provider().toInputStream().use { input ->
                        materials.import(styleId, materialId.toString(), part.originalFileName.orEmpty(), input)
                    }
                } ?: throw NotFoundException("Distill style not found")
                call.respond(HttpStatusCode.Created, material)
                return@post
            } finally {
                part.dispose()
            }
        }
    }

    post("/styles/{id}/materials/activate") {
        val styleId = requirePathParam(call, "id", "style id")
        val request = call.receive<DistillActivateMaterialWebRequest>()
        call.respond(DistillMaterialsWebResponse(materials.activate(styleId, request.materialId)))
    }

    get("/styles/{id}/capacity") {
        val styleId = requirePathParam(call, "id", "style id")
        val modelId = call.request.queryParameters["modelId"]?.takeIf { it.isNotBlank() }
        val capacity = services.jobService.capacity(styleId, modelId?.let { DistillModelSelection(modelId = it) })
            ?: throw NotFoundException("Distill style not found")
        call.respond(capacity)
    }

    post("/materials/{id}/edit") {
        val materialId = requirePathParam(call, "id", "material id")
        val request = call.receive<DistillEditMaterialWebRequest>()
        val result = try {
            materials.edit(materialId, request.baseRevision, request.edit)
        } catch (error: IllegalArgumentException) {
            throw BadRequestException(error.message ?: "Invalid material edit")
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
        val material = materials.restore(requirePathParam(call, "id", "material id"))
            ?: throw NotFoundException("Distill material not found")
        call.respond(material)
    }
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
    id == DistillTemplate.BUILTIN_BRIEF_ID || id == DistillTemplate.BUILTIN_DETAILED_ID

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
            val (status, message) = distillJobRejectedStatusAndMessage(result.errorCode)
            call.respond(
                status,
                DistillJobRejectedWebResponse(
                    error = message,
                    code = status.value,
                    errorCode = result.errorCode,
                    selectionSnapshot = result.selectionSnapshot,
                    activeJob = result.activeJob,
                    currentStyleRevision = result.currentStyleRevision,
                    currentSourceId = result.currentSourceId,
                    currentSourceVersion = result.currentSourceVersion,
                ),
            )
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
        DistillErrorCodes.EMPTY_SOURCE,
        DistillErrorCodes.EMPTY_SELECTION,
        DistillErrorCodes.NO_TARGET_BLOCKS,
            -> HttpStatusCode.BadRequest to "Distill job input is incomplete"
        else -> HttpStatusCode.BadRequest to "Distill job rejected"
    }

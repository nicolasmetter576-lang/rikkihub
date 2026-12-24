package me.rerere.rikkihub.web.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkAction
import me.rerere.rikkihub.data.board.WorkCoverage
import me.rerere.rikkihub.data.board.WorkDiagnosis
import me.rerere.rikkihub.data.board.WorkKind
import me.rerere.rikkihub.data.board.WorkStage
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.WorkVersion
import me.rerere.rikkihub.data.board.actions
import me.rerere.rikkihub.data.board.diagnose
import me.rerere.rikkihub.data.board.isReview
import me.rerere.rikkihub.data.board.internalRecord
import me.rerere.rikkihub.data.board.workErrorCode
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.DeliveryByteRange
import me.rerere.rikkihub.service.WorkCoordinator
import me.rerere.rikkihub.service.WorkDeliveryItem
import me.rerere.rikkihub.service.WorkDeliveryProjection
import me.rerere.rikkihub.service.WorkSupplementDestination
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.NotFoundException

// Do not serialize a task or attempt directly. Leases, dispatch inputs and connection
// identities are internal. Large content is read separately by immutable version.
@Serializable
internal data class WebWorkTask(
    val id: String,
    val conversationId: String,
    val anchor: String,
    val role: String,
    val label: String,
    val backend: String,
    val status: WorkStatus,
    val attempt: Int,
    val revision: Long,
    val createdAt: Long,
    val updatedAt: Long,
    val parentId: String?,
    val controlParentId: String?,
    val waitIds: List<String>,
    val waitAny: Boolean,
    val questionId: String?,
    val independent: Boolean,
    val autoWake: Boolean,
    val pauseRequested: Boolean,
    val resumeStatus: WorkStatus?,
    val error: String?,
    val inputId: String,
    val resultId: String?,
    val draftId: String?,
    val actions: List<WorkAction>,
    val deferred: Boolean = false,
    val questionTarget: String? = null,
    val recoveryEvidence: String? = null,
)

internal fun webWorkTasks(
    tasks: List<WorkTask>, deferred: Set<String> = emptySet(), recipients: Map<String, String> = emptyMap(),
): List<WebWorkTask> {
    val byId = tasks.associateBy { it.id }
    val parents = mutableSetOf<String>()
    for (task in tasks) {
        if (task.status.terminal) continue
        var parent = task.controlParentId
        while (parent != null && parents.add(parent)) parent = byId[parent]?.controlParentId
    }
    return tasks.map {
        WebWorkTask(
            it.id, it.conversationId, it.anchor, it.role, it.label, it.backend, it.status,
            it.attempt, it.revision, it.createdAt, it.updatedAt, it.parentId, it.controlParentId,
            it.waitIds, it.waitAny, it.questionId, it.independent, it.autoWake, it.pauseRequested, it.resumeStatus,
            it.error.workErrorCode(), it.inputId, it.resultId, it.draftId, it.actions(it.id in parents), it.id in deferred, it.questionId?.let(recipients::get),
        )
    }
}

@Serializable
private data class WebAttempt(
    val attempt: Int, val status: WorkStatus, val startedAt: Long, val finishedAt: Long?,
    val waitIds: List<String>, val steps: Int, val tokens: Long?, val cost: Double?, val error: String?,
)

@Serializable
private data class WebOperation(
    val attempt: Int, val name: String, val stage: WorkStage, val createdAt: Long,
    val updatedAt: Long, val scope: String, val error: String?,
)

@Serializable
private data class WebDelivery(
    val id: String, val senderId: String?, val targetId: String, val kind: WorkKind, val stage: WorkStage,
    val versionId: String?, val questionId: String?, val wake: Boolean, val attempt: Int?, val error: String?,
    val coverage: WorkCoverage, val sentBytes: Long?, val createdAt: Long, val updatedAt: Long,
    val sentAt: Long?, val receivedAt: Long?, val awakenedAt: Long?, val processedAt: Long?,
)

@Serializable
private data class WebWorkBrief(
    val evidence: String?,
    val request: String?,
    val question: String?,
    val saved: List<String>,
    val issues: Int,
    val draftBytes: Long?,
)

@Serializable
private data class WebDeliveryItem(
    val key: String,
    val eventId: String? = null,
    val versionId: String,
    val label: String,
    val attempt: Int,
    val kind: String,
    val incoming: Boolean,
    val senderId: String? = null,
    val targetId: String,
    val submitted: String,
    val delivered: String,
    val executed: String,
    val retainedBytes: Long? = null,
    val totalBytes: Long,
    val missingStartBytes: Long? = null,
    val missingRanges: List<DeliveryByteRange> = emptyList(),
    val hasEvidence: Boolean,
    val discarded: Boolean = false,
)

@Serializable
private data class WebSupplementTarget(
    val mode: String,
    val conversationId: String? = null,
    val conversationTitle: String? = null,
)

@Serializable
private data class WebTurnWorkDelivery(
    val matched: Boolean,
    val taskId: String? = null,
    val attempt: Int? = null,
    val items: List<WebDeliveryItem> = emptyList(),
    val supplement: WebSupplementTarget? = null,
    val matchedInputIndices: List<Int> = emptyList(),
)

private fun WorkDeliveryItem.toWeb(): WebDeliveryItem = WebDeliveryItem(
    key = key,
    eventId = eventId,
    versionId = versionId,
    label = label,
    attempt = attempt,
    kind = kind,
    incoming = incoming,
    senderId = senderId,
    targetId = targetId,
    submitted = submitted,
    delivered = delivered,
    executed = executed,
    retainedBytes = retainedBytes,
    totalBytes = totalBytes,
    missingStartBytes = missingStartBytes,
    missingRanges = missingRanges,
    hasEvidence = hasEvidence,
    discarded = discarded,
)

private fun WorkSupplementDestination.toWeb(): WebSupplementTarget = when (this) {
    is WorkSupplementDestination.MainChatDraft -> WebSupplementTarget(
        mode = mode,
        conversationId = conversationId,
        conversationTitle = conversationTitle,
    )
    else -> WebSupplementTarget(mode = mode)
}

@Serializable
private data class WebWorkDetail(
    val attempts: List<WebAttempt>,
    val operations: List<WebOperation>,
    val deliveries: List<WebDelivery>,
    val files: List<WorkVersion>,
    val diagnosis: WorkDiagnosis?,
    val review: WorkLedger.Review?,
    val deliveryItems: List<WebDeliveryItem> = emptyList(),
    val supplement: WebSupplementTarget? = null,
)

@Serializable
private data class ContinueFragment(
    val operationId: String, val attempt: Int, val revision: Long,
    val draftId: String, val fragmentId: String, val offset: Int,
)

@Serializable
private data class ControlRequest(
    val operationId: String,
    val attempt: Int,
    val revision: Long,
    val action: WorkAction,
    val scope: Map<String, Long>? = null,
    val redirect: Boolean = false,
    val destination: DocumentTarget? = null,
    val evidence: String? = null,
)

@Serializable
private data class Instruction(
    val operationId: String, val attempt: Int, val revision: Long, val text: String,
    val action: String? = null, val question: String? = null,
)

@Serializable
private data class ReviewRequest(
    val attempt: Int, val revision: Long, val decision: WorkLedger.Decision,
)

@Serializable
private data class DeferRequest(val attempt: Int, val revision: Long, val evidence: String)

@Serializable
private data class DocumentSave(
    val conversationId: String, val label: String, val text: String, val previousId: String? = null,
)

@Serializable
private data class TargetChat(val id: String, val title: String, val recipient: WorkLedger.Recipient)

@Serializable
private data class DocumentTarget(
    val conversationId: String, val recipient: WorkLedger.Recipient, val companion: Boolean = false, val operationId: String,
    val anchor: String? = null,
)

internal suspend fun WorkCoordinator.webWorkSummaries(tasks: List<WorkTask>): List<WebWorkTask> {
    val recipients = tasks.mapNotNull { it.questionId }.mapNotNull { id ->
        ledger.delivery(id)?.let { id to it.targetId }
    }.toMap()
    val rows = webWorkTasks(tasks, ledger.deferred(), recipients)
    return rows.mapIndexed { index, row ->
        if (row.status == WorkStatus.INTERRUPTED || row.status == WorkStatus.UNKNOWN) {
            val task = tasks[index]
            val plan = recovery(task)
            row.copy(recoveryEvidence = plan.key,
                actions = if (plan.canResume(task)) row.actions else row.actions - WorkAction.RESUME)
        } else row
    }
}

internal fun Route.workRoutes(
    chat: ChatService,
    conversations: ConversationRepository,
) {
    val work = chat.work ?: return
    val ledger = work.ledger

    suspend fun ApplicationCall.task(): WorkTask {
        response.header(HttpHeaders.CacheControl, "private, no-store")
        return ledger.get(parameters["task"].toUuid("task id").toString())
            ?: throw NotFoundException("Task unavailable")
    }

    suspend fun ApplicationCall.version(): WorkVersion {
        response.header(HttpHeaders.CacheControl, "private, no-store")
        return ledger.version(parameters["version"].toUuid("version id").toString())
            ?.takeIf { it.kind in setOf("DOCUMENT", "INPUT", "DRAFT", "MESSAGE") }
            ?: throw NotFoundException("Version unavailable")
    }

    suspend fun target(id: String): String {
        val uuid = id.toUuid("conversation id")
        if (!conversations.existsConversationById(uuid)) throw NotFoundException("Conversation not found")
        return uuid.toString()
    }

    suspend fun ApplicationCall.accepted(ok: Boolean) {
        if (!ok) throw ConflictException("Work changed. Refresh before acting.")
        respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
    }

    route("/work") {
        get {
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            val conversationId = call.request.queryParameters["conversationId"]?.toUuid("conversation id")
            val tasks = if (conversationId == null) ledger.active() else ledger.list(conversationId.toString())
            call.respond(work.webWorkSummaries(tasks))
        }
        get("/recovery") {
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(work.webWorkSummaries(ledger.pendingRecovery()))
        }
        get("/turn-delivery") {
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            val conversationUuid = call.request.queryParameters["conversationId"].toUuid("conversation id")
            val messageUuid = call.request.queryParameters["messageId"].toUuid("message id")
            if (!conversations.existsConversationById(conversationUuid)) {
                call.respond(WebTurnWorkDelivery(matched = false))
                return@get
            }
            val conversation = conversations.getConversationById(conversationUuid, seedBaseline = false)
            val message = conversation?.messageNodes?.firstNotNullOfOrNull { node ->
                if (node.currentMessage.id == messageUuid) node.currentMessage
                else node.messages.firstOrNull { it.id == messageUuid }
            }
            if (message == null || message.cliInput.isEmpty()) {
                call.respond(WebTurnWorkDelivery(matched = false))
                return@get
            }
            val inputs = message.cliInput
            val workIndices = inputs.indices.filter { index ->
                val input = inputs[index]
                input.kind == "work" || input.kind == "reference" && input.messageId == null && input.role == null
            }
            val projected = WorkDeliveryProjection.projectTurnWorkDelivery(
                work = work,
                conversationId = conversationUuid.toString(),
                cliInputs = workIndices.map(inputs::get),
            ) { cid ->
                conversations.getActiveConversationSummaries(listOf(cid))[cid]?.title
            }
            if (projected == null) {
                call.respond(WebTurnWorkDelivery(matched = false))
                return@get
            }
            call.respond(
                WebTurnWorkDelivery(
                    matched = true,
                    taskId = projected.task.id,
                    attempt = projected.attempt,
                    items = projected.items.map { it.toWeb() },
                    supplement = projected.destination.toWeb(),
                    matchedInputIndices = workIndices.filter { inputs[it].attempt == projected.request },
                ),
            )
        }
        route("/tasks/{task}") {
            get {
                val task = call.task()
                val rawOperations = ledger.operations(task.id)
                val rawDeliveries = ledger.deliveries(task.id)
                val rawAttempts = ledger.attempts(task.id)
                val evidence = ledger.deliveryEvidence(task)
                val attempts = rawAttempts.map {
                    WebAttempt(it.attempt, it.status, it.startedAt, it.finishedAt, it.waitIds, it.steps, it.tokens, it.cost, it.error.workErrorCode())
                }
                val operations = rawOperations
                    .filterNot(WorkDeliveryProjection::isInternalDeliveryRecord)
                    .map {
                        WebOperation(it.attempt, it.name, it.stage, it.createdAt, it.updatedAt,
                            it.scope.takeIf { _ -> it.internalRecord && it.name in setOf("CONTEXT", "SUBAGENT_LOG", "CONTINUATION") }.orEmpty(),
                            it.error.workErrorCode())
                    }
                val deliveries = rawDeliveries.map {
                    WebDelivery(
                        it.id, it.senderId, it.targetId, it.kind, it.stage, it.versionId, it.questionId,
                        it.wake, it.attempt, it.error.workErrorCode(), it.coverage, it.sentBytes, it.createdAt,
                        it.updatedAt, it.sentAt, it.receivedAt, it.awakenedAt, it.processedAt,
                    )
                }
                val diagnosis = task.diagnose(rawDeliveries, rawOperations)
                val review = if (task.status in setOf(WorkStatus.UNKNOWN, WorkStatus.INTERRUPTED) || rawOperations.any { it.isReview })
                    work.review(task).takeIf { !it.recordOnly || it.issues.isNotEmpty() } else null
                val isAgy = task.backend.startsWith("AGY") ||
                    rawOperations.any(WorkDeliveryProjection::isInternalDeliveryRecord)
                val deliveryItems = WorkDeliveryProjection.projectItems(
                    task, rawDeliveries, evidence, rawAttempts, isAgy, ledger::version,
                ).map { it.toWeb() }
                val activeChat = conversations.getActiveConversationSummaries(listOf(task.conversationId))[task.conversationId]
                val destination = WorkDeliveryProjection.projectSupplementDestination(
                    task, rawOperations, diagnosis, review, activeChat?.title,
                )
                val supplement = destination.toWeb()
                call.respond(WebWorkDetail(
                    attempts, operations, deliveries, ledger.files(task.id), diagnosis, review,
                    deliveryItems, supplement,
                ))
            }
            get("/brief") {
                val task = call.task()
                val review = if (task.status in setOf(WorkStatus.INTERRUPTED, WorkStatus.UNKNOWN)) ledger.review(task) else null
                call.respond(WebWorkBrief(
                    evidence = review?.key,
                    request = if (review != null) ledger.excerpt(task.inputId, assignment = task.parentId != null) else null,
                    question = task.questionId?.let { ledger.delivery(it)?.versionId }?.let { ledger.excerpt(it) },
                    saved = review?.saved.orEmpty().map { it.label },
                    issues = review?.issues.orEmpty().size,
                    draftBytes = task.draftId?.let { ledger.version(it)?.bytes },
                ))
            }
            get("/tree") {
                val task = call.task()
                call.respond(webWorkTasks(ledger.previewTree(task.id)))
            }
            post("/continue-text") {
                val request = call.receive<ContinueFragment>()
                val task = call.task().copy(attempt = request.attempt, revision = request.revision)
                call.accepted(ledger.resumeText(task,
                    request.draftId.toUuid("draft id").toString(), request.fragmentId.toUuid("fragment id").toString(),
                    request.offset, request.operationId.toUuid("operation id").toString()))
            }
            post("/control") {
                val request = call.receive<ControlRequest>()
                val task = call.task()
                val operation = request.operationId.toUuid("operation id").toString()
                if ((request.action == WorkAction.STOP_TREE) != (request.scope != null)) {
                    throw BadRequestException("Tree scope required only for recursive stop")
                }
                if (request.destination != null) {
                    if (!request.redirect || request.action != WorkAction.RETRY) throw BadRequestException("Expected a redirect")
                    val destination = request.destination
                    call.accepted(work.redirect(task.copy(attempt = request.attempt, revision = request.revision),
                        target(destination.conversationId), destination.recipient, destination.companion, operation, destination.anchor))
                    return@post
                }
                // The ledger checks the recorded operation before checking the current revision.
                call.accepted(work.control(
                    task.copy(attempt = request.attempt, revision = request.revision),
                    operation, request.action, request.scope, request.redirect, request.evidence,
                ))
            }
            post("/defer") {
                val request = call.receive<DeferRequest>()
                call.accepted(ledger.defer(call.task().copy(attempt = request.attempt, revision = request.revision), request.evidence))
            }
            post("/resolve") {
                val request = call.receive<ReviewRequest>()
                request.decision.operationId.toUuid("operation id")
                call.accepted(work.resolve(call.task().copy(attempt = request.attempt, revision = request.revision), request.decision))
            }
            post("/instruct") {
                val request = call.receive<Instruction>()
                val task = call.task()
                if (request.text.isBlank()) throw BadRequestException("Empty instruction")
                val question = when (request.action) {
                    null -> task.questionId
                    "REPLY" -> request.question?.takeIf { it.isNotBlank() } ?: throw BadRequestException("Missing original question")
                    "INSTRUCTION" -> null
                    else -> throw BadRequestException("Unknown instruction type")
                }
                if (!work.instruct(task.copy(attempt = request.attempt, revision = request.revision),
                        request.text, request.operationId.toUuid("operation id").toString(), question)) {
                    throw ConflictException(if (question != null) "The original question changed or was already answered. Your draft was not sent."
                        else "The task changed. Your draft was not sent.")
                }
                call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
            }
        }
        get("/targets/{id}/questions") {
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            val id = call.parameters["id"].toUuid("conversation id").toString()
            call.respond(work.anchors(target(id)))
        }
        get("/targets") {
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            val assistant = call.request.queryParameters["assistantId"].toUuid("assistant id")
            val chats = conversations.getConversationsOfAssistant(assistant).first()
            call.respond(chats.map { TargetChat(it.id.toString(), it.title, WorkLedger.Recipient(it)) })
        }
        get("/documents") {
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            val id = call.request.queryParameters["conversationId"]?.toUuid("conversation id")
            call.respond(ledger.versions(id?.toString()))
        }
        post("/documents") {
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            val request = call.receive<DocumentSave>()
            if (request.label.isBlank()) throw BadRequestException("Missing document name")
            val id = request.conversationId
            if (request.previousId == null && id.isNotEmpty()) target(id)
            if (request.previousId != null) {
                val previous = ledger.version(request.previousId)
                if (previous == null || previous.kind != "DOCUMENT" || previous.conversationId != id) {
                    throw ConflictException("Document owner changed")
                }
            }
            call.respond(ledger.save(id, request.label, request.text, request.previousId))
        }
        route("/versions/{version}") {
            get {
                call.respond(call.version())
            }
            get("/content") {
                val version = call.version()
                call.response.header("X-Content-Type-Options", "nosniff")
                if (call.request.queryParameters["download"] == "true") {
                    call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"work-${version.id}.txt\"")
                }
                call.respondOutputStream(
                    contentType = ContentType.Text.Plain.withCharset(Charsets.UTF_8),
                    contentLength = version.bytes,
                ) {
                    ledger.copyTo(version.id, this)
                }
            }
            for (action in listOf("reference", "transfer")) {
                post("/$action") {
                    val request = call.receive<DocumentTarget>()
                    val version = call.version()
                    if (version.kind != "DOCUMENT") throw BadRequestException("A published document is required")
                    val id = target(request.conversationId)
                    val operation = request.operationId.toUuid("operation id").toString()
                    call.accepted(if (action == "reference") {
                        ledger.reference(id, version.id, request.recipient)
                    } else {
                        work.transfer(version.id, id, request.recipient, request.companion, operation)
                    })
                }
            }
        }
    }
}

package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.rikkihub.data.ai.transformers.OcrFailureException
import me.rerere.rikkihub.data.ai.transformers.OcrRecovery
import me.rerere.rikkihub.data.cli.CliHandoffException
import me.rerere.rikkihub.data.cli.CliInputTooLargeException
import me.rerere.rikkihub.data.cli.CliToolsUnavailableException
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.ChatRequestRecovery
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.ForbiddenException
import me.rerere.rikkihub.web.canUseSiwc
import me.rerere.rikkihub.web.runWhileAuthValid
import me.rerere.rikkihub.web.dto.RegenerateRequest
import me.rerere.rikkihub.web.dto.SendMessageRequest
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

@Serializable
internal data class CliChatError(
    val id: String, val code: String, val message: String,
    val actualBytes: Long? = null, val limitBytes: Int? = null,
    val canSendWithoutTools: Boolean? = null, val toolCount: Int? = null,
)

internal fun Throwable.cliError(id: String): CliChatError? {
    for (cause in generateSequence(this) { it.cause }) {
        val message = sanitizePublicError(cause.message)
        when (cause) {
            is CliToolsUnavailableException -> return CliChatError(id, "CLI_TOOLS_UNAVAILABLE", message,
                canSendWithoutTools = cause.canSendWithoutTools, toolCount = cause.toolCount)
            is CliInputTooLargeException -> return CliChatError(id, "CLI_INPUT_TOO_LARGE", message, cause.actualBytes, cause.limitBytes)
            is OcrFailureException -> return CliChatError(id, "CLI_OCR_FAILED", message)
            is CliHandoffException -> return CliChatError(id, "CLI_HANDOFF_FAILED", message)
        }
    }
    return null
}

internal fun JsonObject.chatRecovery(): ChatRequestRecovery {
    fun flag(key: String) = get(key)?.let {
        (it as? JsonPrimitive)?.takeUnless { v -> v.isString }?.booleanOrNull ?: throw BadRequestException("Invalid $key")
    } ?: false
    val ocr = when (val value = get("ocrRecovery")) {
        null, JsonNull -> null
        JsonPrimitive("text_only") -> OcrRecovery.TextOnly
        JsonPrimitive("offline") -> OcrRecovery.Offline
        is JsonObject -> OcrRecovery.Model((value["modelId"] as? JsonPrimitive)?.content.toUuid("modelId"),
            (value["effort"] as? JsonPrimitive)?.takeIf { it.isString }?.content)
        else -> throw BadRequestException("Invalid ocrRecovery")
    }
    return ChatRequestRecovery(pureTextWithoutTools = flag("pureTextWithoutTools"), recentOnly = flag("recentOnly"),
        skipQubaguRefine = flag("skipQubaguRefine"), ocr = ocr)
}

internal fun Route.cliConversationRoutes(chat: ChatService, settingsStore: SettingsStore, repository: ConversationRepository) {
    suspend fun ApplicationCall.prepare(id: Uuid, assistantId: Uuid? = null): me.rerere.rikkihub.data.siwc.SiwcPermit? {
        chat.prepareChat(id, preferredAssistantId = assistantId)
        val conversation = chat.getConversationFlow(id).value
        if (conversation.cliSession != null) throw ConflictException("请在普通助手会话中重试")
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(conversation.assistantId)
        val model = settings.findModelById(chat.assistiveModelOverrideId(id) ?: assistant?.chatModelId ?: settings.chatModelId)
        val permit = chat.chatPlanPermit(model) ?: return null
        if (!canUseSiwc()) throw ForbiddenException("Sign in to use your ChatGPT plan")
        return permit
    }

    route("/conversations/{id}/cli") {
        post("/messages") {
            val id = call.parameters["id"].toUuid()
            val body = call.receive<JsonObject>()
            val recovery = body.chatRecovery()
            val request = body.decodeConversationMutation(SendMessageRequest.serializer())
            if (!request.answer || request.previewToken != null || !request.expectedCliAgentId.isNullOrEmpty() ||
                body["expectedFreehand"] == JsonPrimitive(true)
            ) {
                throw BadRequestException("仅支持普通会话发送")
            }
            val requestMessageId = request.messageId?.takeIf { it.isNotBlank() }?.toUuid("message id")
            val operation = request.webOperation?.takeIf { it.isNotBlank() }?.toUuid("send operation") ?: requestMessageId
            if (operation != null && chat.receivedWebSend(id, operation)) {
                call.respondToSend(repository, chat, id, operation)
                return@post
            }
            if (requestMessageId != null) {
                try {
                    chat.checkExternalMessageIdAvailable(id, requestMessageId, operation)
                } catch (conflict: me.rerere.rikkihub.data.mutation.MutationConflictException) {
                    conflict.sendConflict("MESSAGE_ID_CONFLICT")
                }
            }
            request.checkWorkspaceFields(false)
            val assistantId = request.expectedAssistantId?.toUuid("assistant id")
            val permit = call.prepare(id, assistantId)
            val current = chat.getConversationFlow(id).value
            val target = request.captureWorkspace(chat, current, settingsStore.settingsFlow.value)
            if (assistantId != null && assistantId != current.assistantId) {
                throw CodedApiException(HttpStatusCode.Conflict, "ASSISTANT_CHANGED", "The active assistant changed")
            }
            request.folderId?.takeIf { it.isNotBlank() }?.let { chat.updateDraftConversationFolder(id, it.toUuid()) }
            applyInitialConversationInjections(chat, settingsStore, id, request.modeInjectionIds, request.lorebookIds, request.diceIds)
            request.initialTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { chat.updateDraftConversationTitle(id, it) }
            val skipAttachedId = request.skipAttachedMessageId?.takeIf { it.isNotBlank() }?.toUuid("skipAttachedMessageId")
            try {
                if (skipAttachedId != null) {
                    chat.skipAttachedAndSend(
                        id, skipAttachedId, request.parts, siwcPermit = permit,
                        expectedCliAgentId = "", expectedFreehand = false, recovery = recovery,
                        expectedBranch = request.expectedBranch, webOperation = operation,
                        expectedWorkspace = target, historyChoice = request.historyChoice,
                        messageId = requestMessageId,
                        expectedRunId = request.expectedRunId?.toUuid("run id"),
                    )?.await()
                } else {
                    chat.sendMessage(
                        id, request.parts, siwcPermit = permit, expectedCliAgentId = "", expectedFreehand = false, recovery = recovery,
                        expectedBranch = request.expectedBranch, webOperation = operation,
                        expectedWorkspace = target, historyChoice = request.historyChoice,
                        messageId = requestMessageId,
                    )?.await()
                }
            } catch (blocked: ChatService.AttachedSendBlockingException) {
                throw CodedApiException(HttpStatusCode.Conflict, "ATTACHED_SEND_PENDING", blocked.message.orEmpty(),
                    messageId = blocked.messageId.toString())
            } catch (conflict: me.rerere.rikkihub.data.mutation.MutationConflictException) {
                if (operation == null || conflict.message != "SEND_CANCELLED") {
                    conflict.sendConflict(if (skipAttachedId != null) "ATTACHED_SEND_EXCLUDE_FAILED" else "CLI_CHANGED")
                }
            }
            call.respondToSend(repository, chat, id, operation)
        }
        post("/regenerate") {
            val id = call.parameters["id"].toUuid()
            val body = call.receive<JsonObject>()
            val request = body.decodeConversationMutation(RegenerateRequest.serializer())
            val messageId = request.messageId.toUuid("messageId")
            val operation = request.operationId?.takeIf { it.isNotBlank() }?.toUuid("operationId")
            val retryOf = (body["errorId"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.toUuid("errorId")
            repository.regenerationStatus(id, operation, messageId)?.let { status ->
                call.respond(HttpStatusCode.Accepted, mapOf("status" to status))
                return@post
            }
            val permit = call.prepare(id)
            val recovery = body.chatRecovery()
            val current = chat.regenerationSource(id) ?: chat.getConversationFlow(id).value
            current.checkReplyPath(request.expectedReplyEpoch, request.expectedPathStamp)
            val following = request.followingIds()
            val message = repository.regenerationTarget(current, messageId)
            if (message.role == me.rerere.ai.core.MessageRole.USER) {
                try {
                    val attachedStatus = chat.trySubmitAttachedSend(
                        conversationId = id,
                        messageId = messageId,
                        operationId = operation,
                        confirmChanged = request.confirmChanged,
                        siwcPermit = permit,
                        recovery = recovery,
                        retryOf = retryOf,
                        unanswered = request.unanswered,
                        expectedRunId = request.expectedRunId?.toUuid("run id"),
                        expectedWorkspace = request.expectedWorkspace,
                        historyChoice = request.historyChoice,
                    )
                    if (attachedStatus != null) {
                        call.respond(HttpStatusCode.Accepted, mapOf("status" to attachedStatus))
                        return@post
                    }
                } catch (confirm: ChatService.AttachedSendNeedsConfirmationException) {
                    throw CodedApiException(HttpStatusCode.Conflict, "ATTACHED_SEND_CHANGED", confirm.message.orEmpty())
                } catch (conflict: me.rerere.rikkihub.data.mutation.MutationConflictException) {
                    conflict.sendConflict("ATTACHED_SEND_STALE")
                }
            }
            try {
                chat.regenerateAtMessage(
                    id, message, siwcPermit = permit, recovery = recovery, operationId = operation,
                    expectedFollowing = following, expectedReplyEpoch = current.replyEpoch,
                    expectedPathStamp = request.expectedPathStamp,
                )
            } catch (conflict: me.rerere.rikkihub.data.mutation.MutationConflictException) {
                conflict.sendConflict("HISTORY_EDIT_CHANGED")
            }
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }
        post("/skip-qubagu-refine") {
            call.respond(mapOf("skipped" to chat.skipActiveQubaguRefine(call.parameters["id"].toUuid())))
        }
        sse("/stream") {
            val id = call.parameters["id"].toUuid()
            if (!repository.existsConversationById(id) && chat.getConversationIfLoaded(id) == null) return@sse
            chat.addConversationReference(id)
            try {
                heartbeat {
                    period = 15.seconds
                    event = ServerSentEvent(comments = "hb")
                }
                runWhileAuthValid {
                    chat.cliFeedbackEvents(id).collect { (event, data) -> send(data = data, event = event) }
                }
            } finally {
                chat.removeConversationReference(id)
            }
        }
    }
}

internal fun ChatService.cliFeedbackEvents(id: Uuid): Flow<Pair<String, String>> {
    val progress = getQubaguProgressFlow(id).map { "qubagu_progress" to JsonInstant.encodeToString(it) }
    val errors = this.errors.map { list ->
        list.filter { it.conversationId == id }.mapNotNull { it.error.cliError(it.id.toString()) }
    }.distinctUntilChanged().map { "cli_errors" to JsonInstant.encodeToString(it) }
    val titleFailures = cliTitleFailures.map { set -> set.map(Uuid::toString) }
        .distinctUntilChanged().map { "cli_title_failures" to JsonInstant.encodeToString(it) }
    return merge(progress, errors, titleFailures)
}

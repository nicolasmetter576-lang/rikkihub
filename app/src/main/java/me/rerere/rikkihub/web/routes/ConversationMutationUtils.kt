package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.dto.ConversationMetadataPatch
import me.rerere.rikkihub.web.dto.RegenerateRequest
import me.rerere.rikkihub.web.dto.SendMessageRequest
import kotlin.uuid.Uuid

@Serializable
internal data class NewChatDraft(
    val expectedAssistantId: String,
    val folderId: String? = null,
    val initialTitle: String? = null,
    val modeInjectionIds: List<String>? = null,
    val lorebookIds: List<String>? = null,
    val diceIds: List<String>? = null,
) {
    suspend fun prepare(chat: ChatService, settings: SettingsStore, id: Uuid, assistant: Uuid, folder: Uuid?, changed: () -> Nothing) {
        chat.prepareChat(id, preferredAssistantId = assistant)
        if (chat.getConversationIfLoaded(id)?.assistantId != assistant) changed()
        if (folder != null) chat.updateDraftConversationFolder(id, folder)
        applyInitialConversationInjections(chat, settings, id, modeInjectionIds, lorebookIds, diceIds)
        initialTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { chat.updateDraftConversationTitle(id, it) }
    }
}

private val privateCliBindings = setOf(
    "cliSession", "agyRevision", "agyRevisionProof", "agyRevisionPending", "agyRevisionActive", "agyPreviousSid", "agyFirstNode", "agyHistoryCopies", "agyFragmentCopies", "agyQuestionByAnswer", "agyCarried", "agyCarriedByQuestion", "agyPartlyCarried", "agyOmitted", "agyPendingTurn", "agyVariableChange", "agyRestoreStamp", "agyUnsettled", "agyForkFromSid",
    "localBinding", "hostKey", "runtimeGeneration", "agyVersion",
    "agyBindingId", "agyLoginSource", "agySelectionHash", "agyBindingSource", "agyBindingStatus", "permissionModeExplicit",
    "agyAppliedProfile", "agyProfileSource", "agyProjectionBase", "acpSessionId", "agentProfileHash",
    "systemPromptHash", "historyFingerprint", "cliChoiceHash", "forkStamp", "stopped", "cliInput", "cliNotices",
)

internal fun JsonObject.rejectPrivateCliBindings() {
    if (keys.any { it in privateCliBindings }) throw BadRequestException("CLI history bindings are managed by the app")
}

private val sendErrors = mapOf(
    "CLI_CHANGED" to "CLI selection changed",
    "BRANCH_CHANGED" to "The selected answer changed",
    "ASSISTANT_CHANGED" to "The active assistant changed",
    "WORKSPACE_CHANGED" to "Workspace changed",
    "WORKSPACE_CWD_CHANGED" to "Workspace directory changed",
    "HISTORY_CHOICE" to "Choose the conversation history to include",
    "CONTEXT_CHANGED" to "Refresh the preview",
    "ATTACHED_SEND_CHANGED" to "Send target changed",
    "ATTACHED_SEND_STALE" to "Pending message changed",
    "HISTORY_EDIT_CHANGED" to "Message version changed",
    "FORK_PREFIX_CHANGED" to "The selected history changed",
    "FORK_OPERATION_CHANGED" to "The fork request changed",
    "TOOL_RESULT_CHANGED" to "Tool result changed",
    "MESSAGE_ID_CONFLICT" to "Message ID already exists",
)

internal fun MutationConflictException.sendConflict(fallback: String? = null): Nothing {
    if (message == "FORK_DELETED") {
        throw CodedApiException(HttpStatusCode.Gone, "FORK_DELETED", "The fork was deleted")
    }
    val code = message?.takeIf { it in sendErrors } ?: fallback ?: throw this
    throw CodedApiException(HttpStatusCode.Conflict, code, sendErrors[code] ?: message.orEmpty())
}

internal fun historyChanged(): Nothing =
    throw CodedApiException(HttpStatusCode.Conflict, "HISTORY_EDIT_CHANGED", "Message version changed")

internal fun Conversation.checkReplyPath(expectedReplyEpoch: Long?, expectedPathStamp: String?) {
    if (expectedReplyEpoch != null && expectedReplyEpoch != replyEpoch ||
        expectedPathStamp != null && expectedPathStamp != replyPathStamp
    ) historyChanged()
}

internal fun ApplicationCall.checkReplyPath(chat: Conversation) {
    val query = request.queryParameters
    val epoch = query["expectedReplyEpoch"]?.let {
        it.toLongOrNull() ?: throw BadRequestException("Invalid reply epoch")
    }
    chat.checkReplyPath(epoch, query["expectedPathStamp"])
}

internal fun RegenerateRequest.followingIds(): List<Uuid>? {
    if (expectedFollowing != null && confirmedFollowing != null && expectedFollowing != confirmedFollowing) {
        throw BadRequestException("Inconsistent following messages")
    }
    return (expectedFollowing ?: confirmedFollowing)?.map { it.toUuid("following message id") }
}

internal suspend fun ConversationRepository.regenerationStatus(id: Uuid, operation: Uuid?, messageId: Uuid): String? {
    if (operation == null) return null
    val prior = operationReceipt("agy:$id:$operation") ?: operationReceipt("reply:$id:$operation") ?: return null
    if (prior.beforeToken != messageId.toString()) historyChanged()
    return if (prior.phase == "APPLIED") "completed" else prior.phase.lowercase()
}

internal suspend fun ConversationRepository.regenerationTarget(chat: Conversation, messageId: Uuid): UIMessage {
    val node = chat.getMessageNodeByMessageId(messageId) ?: missingReply(chat.id, messageId)
    return node.currentMessage.takeIf { it.id == messageId } ?: historyChanged()
}

internal suspend fun ConversationRepository.missingReply(id: Uuid, messageId: Uuid): Nothing {
    if (hasOriginalMessage(id, messageId)) historyChanged()
    throw NotFoundException("Message not found")
}

internal suspend fun ConversationRepository.sendPhase(id: Uuid, operation: Uuid): String? {
    val phase = operationReceipt(chatSends.key(id, operation))?.phase
    if (phase != null && phase != "CANCELLED") return phase
    // Ordinary API sends commit the node under a separate key. A committed question must not be offered for resubmission.
    return if (operationReceipt("web-send:$id:$operation")?.phase == "APPLIED") "APPLIED" else phase
}

internal suspend fun ApplicationCall.respondToSend(
    repository: ConversationRepository,
    chatService: ChatService,
    id: Uuid,
    operation: Uuid?,
) {
    // A cancellation may have reached Room while this request was waiting for admission.
    val cancelled = operation != null && repository.sendPhase(id, operation) == "CANCELLED"
    val messageId = operation?.let { chatService.resolvedWebSendMessageId(id, it) }
    val queueRunId = operation?.let { chatService.resolvedWebSendQueueRunId(id, it) }
    respond(
        HttpStatusCode.Accepted,
        buildJsonObject {
            put("status", if (cancelled) "cancelled" else "accepted")
            messageId?.let { put("messageId", it.toString()) }
            queueRunId?.let { put("queueRunId", it.toString()) }
        },
    )
}

internal fun SendMessageRequest.captureWorkspace(chat: ChatService, conversation: Conversation, settings: Settings) =
    try {
        chat.requireWorkspace(conversation, settings, expectedWorkspace)
    } catch (conflict: MutationConflictException) {
        conflict.sendConflict()
    }

internal fun SendMessageRequest.checkWorkspaceFields(expectedFreehand: Boolean?) {
    val target = expectedWorkspace ?: return
    if (expectedAssistantId != null && expectedAssistantId.toUuid("assistant id") != target.assistantId ||
        expectedCliAgentId != null && expectedCliAgentId != target.cliAgentId ||
        expectedFreehand != null && expectedFreehand != target.freehand ||
        expectedBranch != null && expectedBranch != target.branch
    ) throw BadRequestException("Inconsistent expectedWorkspace")
}

internal suspend fun ApplicationCall.optionalSendBody(): JsonObject {
    val text = receiveText()
    if (text.isBlank()) return JsonObject(emptyMap())
    return try {
        JsonInstant.decodeFromString(JsonObject.serializer(), text)
    } catch (_: IllegalArgumentException) {
        throw BadRequestException("Invalid send request")
    }
}

internal fun <T> JsonObject.decodeConversationMutation(serializer: DeserializationStrategy<T>): T {
    rejectPrivateCliBindings()
    if (get("expectedWorkspace") is JsonNull) throw BadRequestException("Invalid expectedWorkspace")
    get("historyChoice")?.takeUnless { it is JsonNull }?.let { choice ->
        val fields = choice as? JsonObject ?: throw BadRequestException("Invalid historyChoice")
        val selected = fields["selected"] as? JsonArray
        if (get("expectedWorkspace") !is JsonObject) throw BadRequestException("Missing expectedWorkspace")
        val valid = when (fields["mode"]) {
            JsonPrimitive("SELECTED") -> !selected.isNullOrEmpty() &&
                !(fields["selectionStamp"] as? JsonPrimitive)?.takeIf { it.isString }?.content.isNullOrBlank()
            JsonPrimitive("CURRENT_ONLY") -> selected.isNullOrEmpty()
            else -> false
        }
        if (!valid) throw BadRequestException("Invalid historyChoice")
    }
    return try {
        JsonInstant.decodeFromJsonElement(serializer, this)
    } catch (_: IllegalArgumentException) {
        throw BadRequestException("Invalid conversation request")
    }
}

/**
 * Parses and validates the merge-patch body.
 *
 * Unknown keys are rejected instead of silently dropped, matching the
 * settings allowlist contract: a misspelled field must not look like a
 * successful save. Setting a non-null customSystemPrompt additionally
 * requires [allowConversationSystemPrompt] of the owning assistant;
 * clearing it is always allowed so a disabled assistant cannot wedge a
 * conversation with a stale override.
 */
fun parseConversationMetadataPatch(
    body: JsonObject,
    allowConversationSystemPrompt: Boolean,
): ConversationMetadataPatch {
    val allowedKeys = setOf("title", "customSystemPrompt", "workspaceCwd", "workspaceCwdScoped")
    body.keys.firstOrNull { it !in allowedKeys }?.let { key ->
        throw BadRequestException("Unknown field: $key")
    }

    var patch = ConversationMetadataPatch()

    body["title"]?.let { value ->
        val title = (value as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.trim()
            ?: throw BadRequestException("title must be a string")
        if (title.isEmpty()) {
            throw BadRequestException("title must not be blank")
        }
        patch = patch.copy(patchedTitle = true, title = title)
    }

    body["customSystemPrompt"]?.let { value ->
        // App 侧空串同样归为清除（ConversationSystemPromptButton 的 ifBlank -> null）
        val prompt = when {
            value is JsonNull -> null
            value is JsonPrimitive && value.isString -> value.content.ifBlank { null }
            else -> throw BadRequestException("customSystemPrompt must be a string or null")
        }
        if (prompt != null && !allowConversationSystemPrompt) {
            throw BadRequestException("Conversation system prompt is not enabled for this assistant")
        }
        patch = patch.copy(patchedCustomSystemPrompt = true, customSystemPrompt = prompt)
    }

    body["workspaceCwd"]?.let { value ->
        val cwd = when {
            value is JsonNull -> null
            value is JsonPrimitive && value.isString -> value.content
            else -> throw BadRequestException("workspaceCwd must be a string or null")
        }
        if (cwd != null) {
            if (!cwd.startsWith("/")) {
                throw BadRequestException("workspaceCwd must be an absolute path")
            }
            if (cwd.split('/').any { it == ".." }) {
                throw BadRequestException("workspaceCwd must not contain '..' segments")
            }
        }
        patch = patch.copy(patchedWorkspaceCwd = true, workspaceCwd = cwd)
    }

    body["workspaceCwdScoped"]?.let { value ->
        val scoped = (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            ?: throw BadRequestException("workspaceCwdScoped must be a boolean")
        patch = patch.copy(workspaceCwdScoped = scoped)
    }

    if (!patch.patchedTitle && !patch.patchedCustomSystemPrompt && !patch.patchedWorkspaceCwd &&
        patch.workspaceCwdScoped == null) {
        throw BadRequestException("Empty patch")
    }

    return patch
}

package me.rerere.rikkihub.web.routes

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.dto.ConversationMetadataPatch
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
    "cliSession", "agyRevision", "agyRevisionProof", "agyRevisionPending", "agyRevisionActive", "agyPreviousSid", "agyFirstNode", "agyHistoryCopies", "agyQuestionByAnswer", "agyCarried", "agyCarriedByQuestion", "agyPartlyCarried", "agyOmitted", "agyPendingTurn", "agyVariableChange", "agyRestoreStamp", "agyUnsettled", "agyForkFromSid",
    "localBinding", "hostKey", "runtimeGeneration", "agyVersion",
)

internal fun JsonObject.rejectPrivateCliBindings() {
    if (keys.any { it in privateCliBindings }) throw BadRequestException("CLI history bindings are managed by the app")
}

internal fun <T> JsonObject.decodeConversationMutation(serializer: DeserializationStrategy<T>): T {
    rejectPrivateCliBindings()
    return try {
        JsonInstant.decodeFromJsonElement(serializer, this)
    } catch (_: SerializationException) {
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

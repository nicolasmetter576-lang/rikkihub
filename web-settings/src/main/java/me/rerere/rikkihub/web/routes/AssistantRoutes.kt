package me.rerere.rikkihub.web.routes

import androidx.core.net.toUri
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkihub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Avatar
import me.rerere.rikkihub.data.model.Tag
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.MemoryRepository
import me.rerere.rikkihub.data.repository.memoryId
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.projectAssistantForWeb
import me.rerere.rikkihub.web.projectAssistantListForWeb
import me.rerere.rikkihub.web.dto.AssistantTagRequest
import me.rerere.rikkihub.web.dto.CreateAssistantRequest
import me.rerere.rikkihub.web.dto.ReorderIdsRequest
import kotlin.uuid.Uuid

fun Route.assistantRoutes(
    settingsStore: SettingsStore,
    conversationRepo: ConversationRepository,
    memoryRepo: MemoryRepository,
    filesManager: FilesManager,
    availableSkillNames: (() -> Set<String>)? = null,
    // null = 不校验工作区是否存在（旧调用点）；聊天栏换绑工作区用
    workspaceExists: (suspend (String) -> Boolean)? = null,
    memoryScheduler: MemoryConsolidationScheduler? = null,
) {
    route("/assistants") {
        post {
            val request = call.receive<CreateAssistantRequest>()
            val assistant = Assistant(name = request.name?.trim().orEmpty())
            settingsStore.update { settings ->
                settings.copy(assistants = settings.assistants + assistant)
            }
            call.respond(HttpStatusCode.Created, projectAssistantForWeb(assistant))
        }

        put("/order") {
            val request = call.receive<ReorderIdsRequest>()
            val ids = parseUuidList(request.ids)
            settingsStore.update { settings ->
                settings.copy(assistants = reorderByIds(settings.assistants, ids) { it.id })
            }
            call.respond(
                HttpStatusCode.OK,
                projectAssistantListForWeb(settingsStore.settingsFlow.value.assistants)
            )
        }

        suspend fun ApplicationCall.saveAssistant(body: JsonObject, removed: Assistant? = null) {
            val id = parameters["id"].toUuid("assistantId")
            val (incoming, localTools) = parseAssistantUpdate(body)
            // Names deleted meanwhile are dropped rather than rejected (the same race the app prunes).
            val enabledSkills = parseEnabledSkillsField(body)?.let { requested ->
                val available = availableSkillNames?.invoke() ?: return@let requested
                requested.filterTo(LinkedHashSet()) { it in available }
            }
            lateinit var existing: Assistant
            lateinit var stored: Assistant
            settingsStore.update { current ->
                existing = current.assistants.find { it.id == id } ?: throw NotFoundException("Assistant not found")
                val merged = mergeAssistant(
                    existing, incoming, localTools, presentKeys = body.keys, enabledSkills = enabledSkills, removed = removed,
                )
                body.effortFor(current, merged.chatModelId, existing.chatModelId, existing.chatCliEffort, "chatCliEffort")
                // PATCH contains only edited values and newly selected members. Old, unrelated
                // references must not block an edit, including when an extension was removed.
                validateAssistantWritable(if (removed == null) merged else incoming, current)
                // 原样带回已存的值不算重新选择：模板删掉后引用仍保留，不能因此挡住别的字段的保存
                stored = withPromptTemplateChoice(merged, incoming, existing, body.keys)
                val chosenTemplate = stored.promptTemplateId
                if (chosenTemplate != null && chosenTemplate != existing.promptTemplateId &&
                    findPromptTemplate(current, chosenTemplate) == null
                ) throw BadRequestException("Unknown prompt template")
                current.copy(assistants = current.assistants.map { if (it.id == id) stored else it })
            }
            if (existing.useGlobalMemory != stored.useGlobalMemory || existing.enableMemory != stored.enableMemory) {
                memoryScheduler?.onAssistantMemoryScopeChanged(id, existing.memoryId, stored.memoryId)
            }
            respond(HttpStatusCode.OK, projectAssistantForWeb(stored))
        }

        put("/{id}") {
            val body = try {
                call.receive<JsonObject>()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw BadRequestException("Invalid assistant payload")
            }
            call.saveAssistant(body)
        }

        patch("/{id}") {
            val patch = call.receive<JsonObject>()
            val changes = patch["changes"] as? JsonObject ?: throw BadRequestException("Missing assistant changes")
            val removed = patch["removed"] as? JsonObject ?: throw BadRequestException("Missing removed selections")
            call.saveAssistant(changes, parseAssistantUpdate(removed).first)
        }

        // Chat-page skill picker: only enabledSkills changes, applied to the latest stored assistant
        // so it never races a concurrent full-assistant save over unrelated fields.
        put("/{id}/skills") {
            val id = call.parameters["id"].toUuid("assistantId")
            val rawBody = try {
                call.receive<JsonObject>()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw BadRequestException("Invalid payload")
            }
            val requested = parseEnabledSkillsField(rawBody) ?: throw BadRequestException("Missing enabledSkills")
            val available = availableSkillNames?.invoke()
            val skills = if (available == null) requested else requested.filterTo(LinkedHashSet()) { it in available }
            if (settingsStore.settingsFlow.value.assistants.none { it.id == id }) throw NotFoundException("Assistant not found")
            var updated: Assistant? = null
            settingsStore.update { current ->
                val assistants = withEnabledSkills(current.assistants, id, skills) ?: return@update current
                updated = assistants.first { it.id == id }
                current.copy(assistants = assistants)
            }
            call.respond(HttpStatusCode.OK, projectAssistantForWeb(updated ?: throw NotFoundException("Assistant not found")))
        }

        // Per-assistant prompt template: only promptTemplateId changes, on the latest stored assistant; null follows the global template.
        put("/{id}/prompt-template") {
            val id = call.parameters["id"].toUuid("assistantId")
            val rawBody = try {
                call.receive<JsonObject>()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw BadRequestException("Invalid payload")
            }
            val requested = when (val value = rawBody["promptTemplateId"]) {
                null -> throw BadRequestException("Missing promptTemplateId")
                is kotlinx.serialization.json.JsonNull -> null
                is kotlinx.serialization.json.JsonPrimitive -> value.contentOrNull ?: throw BadRequestException("Invalid promptTemplateId")
                else -> throw BadRequestException("Invalid promptTemplateId")
            }
            val settings = settingsStore.settingsFlow.value
            if (settings.assistants.none { it.id == id }) throw NotFoundException("Assistant not found")
            if (requested != null && findPromptTemplate(settings, requested) == null) throw BadRequestException("Unknown prompt template")
            var updated: Assistant? = null
            var templateGone = false
            settingsStore.update { current ->
                val target = current.assistants.firstOrNull { it.id == id } ?: return@update current
                // 校验和写入在同一个事务里：期间模板被删掉就不写出悬空引用
                if (requested != null && findPromptTemplate(current, requested) == null) {
                    templateGone = true
                    return@update current
                }
                val next = target.copy(promptTemplateId = requested)
                updated = next
                current.copy(assistants = current.assistants.map { if (it.id == id) next else it })
            }
            if (templateGone) throw BadRequestException("Unknown prompt template")
            call.respond(HttpStatusCode.OK, projectAssistantForWeb(updated ?: throw NotFoundException("Assistant not found")))
        }

        // Chat-bar workspace switch: only workspaceId changes, on the latest stored
        // assistant, like PUT /{id}/skills. It is per assistant, so every conversation of it follows.
        put("/{id}/workspace") {
            val id = call.parameters["id"].toUuid("assistantId")
            val rawBody = try {
                call.receive<JsonObject>()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw BadRequestException("Invalid payload")
            }
            val workspaceId = parseAssistantWorkspaceId(rawBody)
            val expected = rawBody["expectedWorkspaceId"]?.let { parseAssistantWorkspaceId(JsonObject(mapOf("workspaceId" to it))) }
            if (workspaceId != null && workspaceExists != null && !workspaceExists(workspaceId.toString())) {
                throw NotFoundException("Workspace not found")
            }
            if (settingsStore.settingsFlow.value.assistants.none { it.id == id }) throw NotFoundException("Assistant not found")
            var updated: Assistant? = null
            settingsStore.update { current ->
                if ("expectedWorkspaceId" in rawBody && current.assistants.firstOrNull { it.id == id }?.workspaceId != expected) {
                    throw ConflictException("Workspace changed")
                }
                val assistants = withWorkspaceId(current.assistants, id, workspaceId) ?: return@update current
                updated = assistants.first { it.id == id }
                current.copy(assistants = assistants)
            }
            call.respond(HttpStatusCode.OK, projectAssistantForWeb(updated ?: throw NotFoundException("Assistant not found")))
        }

        delete("/{id}") {
            val id = call.parameters["id"].toUuid("assistantId")
            if (isDefaultAssistant(id)) {
                throw BadRequestException("Cannot delete default assistant")
            }
            val settings = settingsStore.settingsFlow.value
            val existing = settings.assistants.find { it.id == id }
                ?: throw NotFoundException("Assistant not found")

            cleanupAssistantFiles(existing, filesManager)
            settingsStore.update { current ->
                current.copy(
                    assistants = current.assistants.filter { it.id != id },
                    assistantId = if (current.assistantId == id) DEFAULT_ASSISTANT_ID else current.assistantId,
                )
            }
            memoryRepo.deleteFilesOfAssistant(id.toString())
            conversationRepo.deleteConversationOfAssistant(id)
            call.respond(HttpStatusCode.NoContent)
        }

        post("/{id}/clone") {
            val id = call.parameters["id"].toUuid("assistantId")
            lateinit var cloned: Assistant
            settingsStore.update { current ->
                val existing = current.assistants.find { it.id == id } ?: throw NotFoundException("Assistant not found")
                cloned = existing.copy(
                    id = Uuid.random(),
                    subagents = existing.subagents.copy(
                        legacyWorkspaceId = null,
                        genericDefaults = existing.subagents.genericDefaults.takeUnless { existing.subagents.followWorkspaceDefaults },
                        followWorkspaceDefaults = false,
                        revision = 0,
                    ),
                    name = "${existing.name} (Clone)",
                    avatar = if (existing.avatar is Avatar.Image) Avatar.Dummy else existing.avatar,
                )
                current.copy(assistants = current.assistants + cloned)
            }
            call.respond(HttpStatusCode.Created, projectAssistantForWeb(cloned))
        }
    }

    route("/assistant-tags") {
        post {
            val request = call.receive<AssistantTagRequest>()
            val name = request.name?.trim().orEmpty()
            if (name.isEmpty()) {
                throw BadRequestException("Tag name must not be blank")
            }
            val tag = Tag(id = Uuid.random(), name = name)
            settingsStore.update { settings ->
                if (settings.assistantTags.any { it.name.equals(name, ignoreCase = true) }) {
                    throw BadRequestException("Tag name already exists")
                }
                settings.copy(assistantTags = settings.assistantTags + tag)
            }
            call.respond(HttpStatusCode.Created, tag)
        }

        put("/{id}") {
            val id = call.parameters["id"].toUuid("tagId")
            val request = call.receive<AssistantTagRequest>()
            val name = request.name?.trim().orEmpty()
            if (name.isEmpty()) {
                throw BadRequestException("Tag name must not be blank")
            }
            lateinit var updated: Tag
            settingsStore.update { settings ->
                val existing = settings.assistantTags.find { it.id == id }
                    ?: throw NotFoundException("Tag not found")
                if (settings.assistantTags.any { it.id != id && it.name.equals(name, ignoreCase = true) }) {
                    throw BadRequestException("Tag name already exists")
                }
                updated = existing.copy(name = name)
                settings.copy(
                    assistantTags = settings.assistantTags.map { if (it.id == id) updated else it },
                )
            }
            call.respond(HttpStatusCode.OK, updated)
        }

        delete("/{id}") {
            val id = call.parameters["id"].toUuid("tagId")
            settingsStore.update { settings ->
                if (settings.assistantTags.none { it.id == id }) {
                    throw NotFoundException("Tag not found")
                }
                settings.copy(
                    assistantTags = settings.assistantTags.filter { it.id != id },
                    assistants = settings.assistants.map { assistant ->
                        assistant.copy(tags = assistant.tags - id)
                    },
                )
            }
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

private fun cleanupAssistantFiles(assistant: Assistant, filesManager: FilesManager) {
    val uris = buildList {
        (assistant.avatar as? Avatar.Image)?.let { add(it.url.toUri()) }
        assistant.background?.let { add(it.toUri()) }
    }
    if (uris.isNotEmpty()) {
        filesManager.deleteChatFiles(uris)
    }
}

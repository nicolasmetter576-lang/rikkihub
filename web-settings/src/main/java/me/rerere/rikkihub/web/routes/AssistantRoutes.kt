package me.rerere.rikkihub.web.routes

import androidx.core.net.toUri
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Avatar
import me.rerere.rikkihub.data.model.DistillLiteralConflict
import me.rerere.rikkihub.data.model.Tag
import me.rerere.rikkihub.data.model.withClonedDistillMetadata
import me.rerere.rikkihub.data.model.workspaceIds
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.MemoryRepository
import me.rerere.rikkihub.data.repository.memoryId
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.CodedApiException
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
    boardRepository: BoardRepository? = null,
) {
    route("/assistants") {
        fun createdAssistant(id: Uuid): JsonObject {
            val settings = settingsStore.settingsFlow.value
            val assistant = settings.assistants.firstOrNull { it.id == id } ?: throw NotFoundException("Assistant not found")
            return projectAssistantForWeb(assistant, settings.workspaceBinding(id), settings.workspaceBindingOperation(id))
        }

        post {
            val request = call.receive<CreateAssistantRequest>()
            val assistant = Assistant(name = request.name?.trim().orEmpty())
            settingsStore.update { settings ->
                settings.copy(assistants = settings.assistants + assistant)
            }
            call.respond(HttpStatusCode.Created, createdAssistant(assistant.id))
        }

        put("/order") {
            val request = call.receive<ReorderIdsRequest>()
            val ids = parseUuidList(request.ids)
            settingsStore.update { settings ->
                settings.copy(assistants = reorderByIds(settings.assistants, ids) { it.id })
            }
            val settings = settingsStore.settingsFlow.value
            call.respond(HttpStatusCode.OK, projectAssistantListForWeb(settings.assistants, settings))
        }

        suspend fun bindWorkspace(
            id: Uuid,
            workspaceId: Uuid?,
            request: JsonObject,
            editRequest: JsonObject? = null,
            workspaceIds: List<Uuid>? = null,
            edit: (Settings, Assistant) -> Assistant,
        ): SettingsStore.WorkspaceCommit {
            fun string(key: String) = request[key]?.let { value ->
                (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw BadRequestException("Invalid $key")
            }
            val bindingId = string("expectedWorkspaceBindingId")
            val expectedExtras = request["expectedExtraWorkspaceIds"]?.let {
                parseAssistantWorkspaceUuidList(it, "expectedExtraWorkspaceIds")
            }
            val expected = request["expectedWorkspaceId"]?.let {
                SettingsStore.WorkspaceExpectation(
                    workspaceId = parseAssistantWorkspaceId(JsonObject(mapOf("workspaceId" to it))),
                    bindingId = bindingId,
                    extraWorkspaceIds = expectedExtras,
                )
            }
            if ((bindingId != null || expectedExtras != null) && expected == null) {
                throw BadRequestException("Missing expectedWorkspaceId")
            }
            val operation = string("bindingOperation")?.toUuid("bindingOperation")
            val assistant = settingsStore.settingsFlow.value.assistants.firstOrNull { it.id == id }
                ?: throw NotFoundException("Assistant not found")
            if (workspaceIds != null) {
                val existingSet = assistant.workspaceIds.toSet()
                if (workspaceExists != null) {
                    for (wsId in workspaceIds) {
                        if ((editRequest == null || wsId !in existingSet) && !workspaceExists(wsId.toString())) {
                            throw NotFoundException("Workspace not found")
                        }
                    }
                }
                return try {
                    settingsStore.changeWorkspaces(id, workspaceIds, expected, operation, editRequest, edit)
                } catch (_: MutationConflictException) {
                    throw CodedApiException(HttpStatusCode.Conflict, "WORKSPACE_CHANGED", "Workspace changed")
                }
            }
            if (workspaceId != null && workspaceExists != null &&
                (editRequest == null || assistant.workspaceId != workspaceId) && !workspaceExists(workspaceId.toString())
            ) throw NotFoundException("Workspace not found")
            return try {
                settingsStore.changeWorkspace(id, workspaceId, expected, operation, editRequest, edit)
            } catch (_: MutationConflictException) {
                throw CodedApiException(HttpStatusCode.Conflict, "WORKSPACE_CHANGED", "Workspace changed")
            }
        }

        suspend fun ApplicationCall.saveAssistant(request: JsonObject, removed: Assistant? = null) {
            val id = parameters["id"].toUuid("assistantId")
            val changes = if (removed != null) request["changes"] as? JsonObject
                ?: throw BadRequestException("Missing assistant changes") else request
            val promptSync = parsePromptPresetSyncOptions(request, changes)
            val literalUpdates = parseDistillLiteralUpdates(request, changes)
            val body = JsonObject(
                changes.filterKeys {
                    it !in setOf(
                        "expectedWorkspaceId",
                        "expectedExtraWorkspaceIds",
                        "expectedWorkspaceBindingId",
                        "bindingOperation",
                        "workspaceBindingId",
                        "workspaceBindingOperation",
                    ) && it !in PROMPT_COORDINATION_KEYS
                },
            )
            val (incoming, localTools) = parseAssistantUpdate(body)
            val enabledSkills = parseEnabledSkillsField(body)?.let { requested ->
                val available = availableSkillNames?.invoke() ?: return@let requested
                requested.filterTo(LinkedHashSet()) { it in available }
            }
            var memoryChange: Pair<Assistant, Assistant>? = null
            var promptConflicts: List<PromptEntryConflictInfo> = emptyList()
            var literalConflicts: List<DistillLiteralConflict> = emptyList()
            var committedAnyChange = false
            fun edit(current: Settings, existing: Assistant): Assistant {
                memoryChange = null
                promptConflicts = emptyList()
                literalConflicts = emptyList()
                committedAnyChange = false

                val mergeResult = mergeAssistantWithCoordination(
                    existing = existing,
                    incoming = incoming,
                    localTools = localTools,
                    presentKeys = body.keys,
                    enabledSkills = enabledSkills,
                    removed = removed,
                    promptSync = promptSync,
                    distillLiteralUpdates = literalUpdates,
                )
                val merged = mergeResult.assistant
                body.effortFor(current, merged.chatModelId, existing.chatModelId, existing.chatCliEffort, "chatCliEffort")
                // PATCH only includes edited fields. Older, unrelated references must remain writable.
                validateAssistantWritable(if (removed == null) merged else incoming, current)
                if (removed != null && ("promptPreset" in body || promptSync.deletedEntryIds.isNotEmpty())) {
                    validatePromptPreset(merged.promptPreset)
                }
                val stored = withPromptTemplateChoice(merged, incoming, existing, body.keys)
                val chosenTemplate = stored.promptTemplateId
                if (chosenTemplate != null && chosenTemplate != existing.promptTemplateId &&
                    findPromptTemplate(current, chosenTemplate) == null
                ) throw BadRequestException("Unknown prompt template")
                if (existing.useGlobalMemory != stored.useGlobalMemory || existing.enableMemory != stored.enableMemory) {
                    memoryChange = existing to stored
                }
                promptConflicts = mergeResult.promptConflicts
                literalConflicts = mergeResult.literalConflicts
                val originalInStore = current.assistants.find { it.id == id } ?: existing
                committedAnyChange = stored != originalInStore
                return stored
            }
            val result = when {
                "extraWorkspaceIds" in body -> {
                    val existingAssistant = settingsStore.settingsFlow.value.assistants.firstOrNull { it.id == id }
                        ?: throw NotFoundException("Assistant not found")
                    val primary = if ("workspaceId" in body) parseAssistantWorkspaceId(body) else existingAssistant.workspaceId
                    val extras = parseAssistantWorkspaceUuidList(body["extraWorkspaceIds"], "extraWorkspaceIds")
                    val combined = (listOfNotNull(primary) + extras).distinct()
                    bindWorkspace(id, combined.firstOrNull(), request, request, workspaceIds = combined, edit = ::edit)
                }
                "workspaceId" in body -> {
                    bindWorkspace(id, parseAssistantWorkspaceId(body), request, request, edit = ::edit)
                }
                else -> {
                    lateinit var commit: SettingsStore.WorkspaceCommit
                    settingsStore.update { current ->
                        val existing = current.assistants.find { it.id == id } ?: throw NotFoundException("Assistant not found")
                        val stored = edit(current, existing)
                        commit = SettingsStore.WorkspaceCommit(stored, current.workspaceBinding(id), current.workspaceBindingOperation(id))
                        if (stored == existing) current
                        else current.copy(assistants = current.assistants.map { if (it.id == id) stored else it })
                    }
                    commit
                }
            }
            memoryChange?.let { (old, next) -> memoryScheduler?.onAssistantMemoryScopeChanged(id, old.memoryId, next.memoryId) }
            val projected = projectAssistantForWeb(result.assistant, result.bindingId, result.bindingOperation)
            if (promptConflicts.isNotEmpty() || literalConflicts.isNotEmpty()) {
                respond(
                    HttpStatusCode.Conflict,
                    buildAssistantConflictResponse(
                        projectedAssistant = projected,
                        committed = committedAnyChange,
                        promptConflicts = promptConflicts,
                        literalConflicts = literalConflicts,
                    ),
                )
            } else {
                respond(HttpStatusCode.OK, projected)
            }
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
            val removed = patch["removed"] as? JsonObject ?: throw BadRequestException("Missing removed selections")
            call.saveAssistant(patch, parseAssistantUpdate(removed).first)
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

        // Chat-bar workspace switch: supports multi-workspace `workspaceIds` (or `workspaceId` + `extraWorkspaceIds`)
        // as well as legacy single-workspace `workspaceId`, applied to the latest stored assistant.
        put("/{id}/workspace") {
            val id = call.parameters["id"].toUuid("assistantId")
            val rawBody = try {
                call.receive<JsonObject>()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw BadRequestException("Invalid payload")
            }
            val result = when {
                "workspaceIds" in rawBody -> {
                    val ids = parseAssistantWorkspaceUuidList(rawBody["workspaceIds"], "workspaceIds")
                    bindWorkspace(id, ids.firstOrNull(), rawBody, workspaceIds = ids) { _, bound -> bound }
                }
                "extraWorkspaceIds" in rawBody -> {
                    val primary = parseAssistantWorkspaceId(rawBody)
                    val extras = parseAssistantWorkspaceUuidList(rawBody["extraWorkspaceIds"], "extraWorkspaceIds")
                    val combined = (listOfNotNull(primary) + extras).distinct()
                    bindWorkspace(id, combined.firstOrNull(), rawBody, workspaceIds = combined) { _, bound -> bound }
                }
                else -> {
                    bindWorkspace(id, parseAssistantWorkspaceId(rawBody), rawBody) { _, bound -> bound }
                }
            }
            call.respond(HttpStatusCode.OK, projectAssistantForWeb(result.assistant, result.bindingId, result.bindingOperation))
        }

        delete("/{id}") {
            val id = call.parameters["id"].toUuid("assistantId")
            if (isDefaultAssistant(id)) {
                throw BadRequestException("Cannot delete default assistant")
            }
            lateinit var existing: Assistant
            settingsStore.update { current ->
                existing = current.assistants.find { it.id == id }
                    ?: throw NotFoundException("Assistant not found")
                current.copy(
                    assistants = current.assistants.filter { it.id != id },
                    assistantId = if (current.assistantId == id) DEFAULT_ASSISTANT_ID else current.assistantId,
                )
            }
            cleanupAssistantFiles(existing, filesManager)
            memoryRepo.deleteFilesOfAssistant(id.toString())
            conversationRepo.deleteConversationOfAssistant(id)
            boardRepository?.unbindAssistant(id.toString())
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
                ).withClonedDistillMetadata(existing)
                current.copy(assistants = current.assistants + cloned)
            }
            call.respond(HttpStatusCode.Created, createdAssistant(cloned.id))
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

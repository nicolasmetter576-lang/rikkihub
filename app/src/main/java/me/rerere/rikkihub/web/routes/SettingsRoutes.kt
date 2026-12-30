package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ModelType
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.model.promptLibraryIds
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.toAssistantUuid
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.dto.UpdateAssistantModelRequest
import me.rerere.rikkihub.web.dto.UpdateAssistantRequest
import me.rerere.rikkihub.web.dto.UpdateAssistantReasoningLevelRequest
import me.rerere.rikkihub.web.dto.UpdateAssistantMcpServersRequest
import me.rerere.rikkihub.web.dto.UpdateAssistantInjectionsRequest
import me.rerere.rikkihub.web.dto.UpdateBuiltInToolRequest
import me.rerere.rikkihub.web.dto.UpdateFavoriteModelsRequest
import me.rerere.rikkihub.web.dto.UpdateSearchEnabledRequest
import me.rerere.rikkihub.web.dto.UpdateSearchServiceRequest
import java.util.Locale

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.repository.WorkspaceRepository

fun Route.settingsRoutes(
    settingsStore: SettingsStore,
    workspaceRepository: WorkspaceRepository? = null,
) {
    route("/settings") {
        post("/assistant") {
            val request = call.receive<UpdateAssistantRequest>()
            val assistantId = request.assistantId.toAssistantUuid("assistantId")

            settingsStore.updateAssistant(assistantId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/assistant/model") {
            val request = call.receive<UpdateAssistantModelRequest>()
            val assistantId = request.assistantId.toAssistantUuid("assistantId")
            val modelId = request.modelId.toUuid("modelId")

            val settings = settingsStore.settingsFlow.value
            if (settings.assistants.none { it.id == assistantId }) {
                throw NotFoundException("Assistant not found")
            }

            val model = settings.findModelById(modelId)
                ?: throw NotFoundException("Model not found")
            if (model.type != ModelType.CHAT) {
                throw BadRequestException("modelId must be a chat model")
            }

            settingsStore.updateAssistantModel(assistantId, modelId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/assistant/thinking-budget") {
            val request = call.receive<UpdateAssistantReasoningLevelRequest>()
            val assistantId = request.assistantId.toAssistantUuid("assistantId")

            val settings = settingsStore.settingsFlow.value
            if (settings.assistants.none { it.id == assistantId }) {
                throw NotFoundException("Assistant not found")
            }

            settingsStore.updateAssistantReasoningLevel(assistantId, request.reasoningLevel)
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/assistant/mcp") {
            val request = call.receive<UpdateAssistantMcpServersRequest>()
            val assistantId = request.assistantId.toAssistantUuid("assistantId")

            val settings = settingsStore.settingsFlow.value
            if (settings.assistants.none { it.id == assistantId }) {
                throw NotFoundException("Assistant not found")
            }

            val validServerIds = settings.mcpServers.map { it.id }.toSet()
            val requestedServerIds = request.mcpServerIds.map { it.toUuid("mcpServerIds") }.toSet()
            if (!validServerIds.containsAll(requestedServerIds)) {
                throw BadRequestException("mcpServerIds contains unknown server id")
            }

            settingsStore.updateAssistantMcpServers(assistantId, requestedServerIds)
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/assistant/injections") {
            val request = call.receive<UpdateAssistantInjectionsRequest>()
            val assistantId = request.assistantId.toAssistantUuid("assistantId")

            val settings = settingsStore.settingsFlow.value
            if (settings.assistants.none { it.id == assistantId }) {
                throw NotFoundException("Assistant not found")
            }

            val validModeInjectionIds = settings.promptLibraryIds()
            val requestedModeInjectionIds =
                request.modeInjectionIds.map { it.toUuid("modeInjectionIds") }.toSet()
            if (!validModeInjectionIds.containsAll(requestedModeInjectionIds)) {
                throw BadRequestException("modeInjectionIds contains unknown injection id")
            }

            val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
            val requestedLorebookIds = request.lorebookIds.map { it.toUuid("lorebookIds") }.toSet()
            if (!validLorebookIds.containsAll(requestedLorebookIds)) {
                throw BadRequestException("lorebookIds contains unknown lorebook id")
            }

            val requestedQuickMessageIds =
                request.quickMessageIds?.map { it.toUuid("quickMessageIds") }?.toSet()
            if (requestedQuickMessageIds != null && !settings.quickMessages.map { it.id }.toSet().containsAll(requestedQuickMessageIds)) {
                throw BadRequestException("quickMessageIds contains unknown quick message id")
            }

            val requestedDiceIds = request.diceIds?.map { it.toUuid("diceIds") }?.toSet()
            if (requestedDiceIds != null && !settings.dice.map { it.id }.toSet().containsAll(requestedDiceIds)) {
                throw BadRequestException("diceIds contains unknown dice id")
            }

            settingsStore.updateAssistantInjections(
                assistantId = assistantId,
                libraryEntryIds = requestedModeInjectionIds,
                lorebookIds = requestedLorebookIds,
                quickMessageIds = requestedQuickMessageIds,
                diceIds = requestedDiceIds,
            )
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/search/enabled") {
            val request = call.receive<UpdateSearchEnabledRequest>()
            val assistantId = request.assistantId.toAssistantUuid("assistantId")

            val settings = settingsStore.settingsFlow.value
            if (settings.assistants.none { it.id == assistantId }) {
                throw NotFoundException("Assistant not found")
            }

            settingsStore.updateAssistantWebSearch(assistantId, request.enabled)
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/search/service") {
            val request = call.receive<UpdateSearchServiceRequest>()

            settingsStore.update { settings ->
                if (settings.searchServices.isEmpty()) {
                    throw BadRequestException("No search services configured")
                }
                if (request.index !in settings.searchServices.indices) {
                    throw BadRequestException("search service index out of range")
                }
                settings.copy(searchServiceSelected = request.index)
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/model/built-in-tool") {
            val request = call.receive<UpdateBuiltInToolRequest>()
            val modelId = request.modelId.toUuid("modelId")
            val targetTool = parseBuiltInTool(request.tool)

            settingsStore.update { settings ->
                val model = settings.findModelById(modelId)
                    ?: throw NotFoundException("Model not found")
                if (model.type != ModelType.CHAT) {
                    throw BadRequestException("modelId must be a chat model")
                }

                val updatedModel = model.copy(
                    tools = if (request.enabled) {
                        model.tools + targetTool
                    } else {
                        model.tools - targetTool
                    }
                )

                settings.copy(
                    providers = settings.providers.map { provider ->
                        provider.editModel(updatedModel)
                    }
                )
            }

            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/favorite-models") {
            val request = call.receive<UpdateFavoriteModelsRequest>()
            val favoriteModelIds = request.modelIds.map { it.toUuid("modelId") }

            settingsStore.update { settings ->
                settings.copy(favoriteModels = favoriteModelIds)
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/shared-cli-workspace") {
            val body = call.receive<JsonObject>()
            val raw = body["workspaceId"]?.let { elem ->
                if (elem is JsonNull) null else elem.jsonPrimitive.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }
            if (raw != null &&
                raw != Settings.SHARED_CLI_WORKSPACE_AUTO &&
                raw != me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID &&
                workspaceRepository != null
            ) {
                val ws = workspaceRepository.getById(raw) ?: throw NotFoundException("Workspace not found")
                if (ws.remoteEnabled) throw BadRequestException("Remote workspace cannot be used as shared CLI runtime")
            }
            settingsStore.update { settings ->
                settings.copy(sharedCliWorkspaceId = raw)
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok", "sharedCliWorkspaceId" to (raw ?: "")))
        }

        post("/display/latex") {
            val body = call.receive<JsonObject>()
            val enabled = (body["enabled"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
                ?: throw BadRequestException("'enabled' must be a boolean")
            settingsStore.update { settings ->
                settings.copy(displaySetting = settings.displaySetting.copy(enableLatexRendering = enabled))
            }
            call.respond(
                HttpStatusCode.OK,
                buildJsonObject {
                    put("status", "ok")
                    put("enableLatexRendering", enabled)
                },
            )
        }

        post("/display/scroll-mode") {
            val body = call.receive<JsonObject>()
            val rawMode = (body["mode"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val mode = me.rerere.rikkihub.data.datastore.ChatScrollMode.fromStorage(rawMode)
                ?: throw BadRequestException("'mode' must be FOLLOW_REPLY, PIN_MESSAGE, or MANUAL")
            settingsStore.update { settings ->
                settings.copy(displaySetting = settings.displaySetting.withChatScrollMode(mode))
            }
            call.respond(
                HttpStatusCode.OK,
                buildJsonObject {
                    put("status", "ok")
                    put("chatScrollMode", mode.name)
                    put("enableAutoScroll", mode == me.rerere.rikkihub.data.datastore.ChatScrollMode.FOLLOW_REPLY)
                },
            )
        }
    }
}

private fun parseBuiltInTool(tool: String): BuiltInTools {
    return when (tool.trim().lowercase(Locale.ROOT)) {
        "search" -> BuiltInTools.Search
        "url_context", "url-context", "urlcontext" -> BuiltInTools.UrlContext
        "image_generation", "image-generation", "imagegeneration" -> BuiltInTools.ImageGeneration
        else -> throw BadRequestException("Unsupported built-in tool")
    }
}

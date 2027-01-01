package me.rerere.rikkihub.desktop.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.rikkihub.desktop.chat.DesktopChatCoordinator
import me.rerere.rikkihub.desktop.storage.DesktopConversationStore
import me.rerere.rikkihub.desktop.storage.DesktopNotePreset
import me.rerere.rikkihub.desktop.storage.DesktopSettingsJson
import me.rerere.rikkihub.desktop.storage.DesktopSettingsStore
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.NotFoundException
import java.util.Locale

fun Route.desktopAssistantRoutes(
    settingsStore: DesktopSettingsStore,
    conversationStore: DesktopConversationStore,
    coordinator: DesktopChatCoordinator,
) {
    route("/settings") {
        post("/assistant") {
            val request = call.receive<DesktopUpdateAssistantRequest>()
            val assistantId = request.assistantId.toDesktopUuid("assistantId")
            settingsStore.selectAssistant(assistantId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/assistant/model") {
            val request = call.receive<DesktopUpdateAssistantModelRequest>()
            val assistantId = request.assistantId.toDesktopUuid("assistantId")
            val modelId = request.modelId.toDesktopUuid("modelId")

            val model = settingsStore.findModelById(modelId)?.second
                ?: throw NotFoundException("Model not found")
            if (model.type != ModelType.CHAT) {
                throw BadRequestException("modelId must be a chat model")
            }

            settingsStore.updateAssistantModel(assistantId, modelId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/assistant/thinking-budget") {
            val request = call.receive<DesktopUpdateAssistantReasoningLevelRequest>()
            val assistantId = request.assistantId.toDesktopUuid("assistantId")
            settingsStore.updateAssistantReasoningLevel(assistantId, request.reasoningLevel)
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/favorite-models") {
            val request = call.receive<DesktopUpdateFavoriteModelsRequest>()
            val ids = request.modelIds.map { it.toDesktopUuid("modelId") }
            settingsStore.setFavoriteModels(ids)
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/display/latex") {
            val body = call.receive<JsonObject>()
            val enabled = (body["enabled"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
                ?: throw BadRequestException("'enabled' must be a boolean")
            settingsStore.updateDisplaySetting { it.copy(enableLatexRendering = enabled) }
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
            val mode = me.rerere.rikkihub.desktop.storage.DesktopDisplaySetting.normalizeChatScrollMode(rawMode)
                ?: throw BadRequestException("'mode' must be FOLLOW_REPLY, PIN_MESSAGE, or MANUAL")
            settingsStore.updateDisplaySetting { it.withChatScrollMode(mode) }
            call.respond(
                HttpStatusCode.OK,
                buildJsonObject {
                    put("status", "ok")
                    put("chatScrollMode", mode)
                    put("enableAutoScroll", mode == "FOLLOW_REPLY")
                },
            )
        }

        post("/model/built-in-tool") {
            val request = call.receive<DesktopUpdateBuiltInToolRequest>()
            val modelId = request.modelId.toDesktopUuid("modelId")
            val targetTool = when (request.tool.trim().lowercase(Locale.ROOT)) {
                "search" -> BuiltInTools.Search
                "url_context", "url-context", "urlcontext" -> BuiltInTools.UrlContext
                "image_generation", "image-generation", "imagegeneration" -> BuiltInTools.ImageGeneration
                else -> throw BadRequestException("Unsupported built-in tool")
            }
            val (provider, model) = settingsStore.findModelById(modelId)
                ?: throw NotFoundException("Model not found")
            if (model.type != ModelType.CHAT) {
                throw BadRequestException("modelId must be a chat model")
            }
            val updated = model.copy(
                tools = if (request.enabled) model.tools + targetTool else model.tools - targetTool,
            )
            val raw = DesktopSettingsJson.encodeToJsonElement(Model.serializer(), updated).jsonObject
            settingsStore.updateModel(provider.id, modelId, raw)
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }
    }

    route("/assistants") {
        post {
            val request = call.receive<DesktopCreateAssistantRequest>()
            val created = settingsStore.createAssistant(name = request.name.orEmpty())
            call.respond(HttpStatusCode.Created, DesktopSettingsStore.projectAssistantForWeb(created))
        }

        put("/order") {
            val request = call.receive<DesktopReorderIdsRequest>()
            val ids = request.ids.map { it.toDesktopUuid("assistant id") }
            val ordered = settingsStore.reorderAssistants(ids)
            call.respond(HttpStatusCode.OK, DesktopSettingsStore.projectAssistantsForWeb(ordered))
        }

        put("/{id}") {
            val id = call.parameters["id"].toDesktopUuid("assistantId")
            val body = call.receive<JsonObject>()
            val saved = settingsStore.updateAssistant(id, body)
            call.respond(HttpStatusCode.OK, DesktopSettingsStore.projectAssistantForWeb(saved))
        }

        patch("/{id}") {
            val id = call.parameters["id"].toDesktopUuid("assistantId")
            val patch = call.receive<JsonObject>()
            val changes = patch["changes"] as? JsonObject
                ?: throw BadRequestException("Missing assistant changes")
            val removed = when (val rawRemoved = patch["removed"]) {
                null -> JsonObject(emptyMap())
                is JsonObject -> rawRemoved
                else -> throw BadRequestException("removed must be an object")
            }
            val saved = settingsStore.patchAssistant(id, changes, removed)
            call.respond(HttpStatusCode.OK, DesktopSettingsStore.projectAssistantForWeb(saved))
        }

        delete("/{id}") {
            val id = call.parameters["id"].toDesktopUuid("assistantId")
            val deleted = settingsStore.deleteAssistant(id)
            if (!deleted) throw NotFoundException("Assistant not found")
            coordinator.deleteConversationsOfAssistant(id)
            call.respond(HttpStatusCode.NoContent)
        }

        post("/{id}/clone") {
            val id = call.parameters["id"].toDesktopUuid("assistantId")
            val cloned = settingsStore.cloneAssistant(id)
            call.respond(HttpStatusCode.Created, DesktopSettingsStore.projectAssistantForWeb(cloned))
        }
    }

    // 批注选项连同顺序整份保存，与手机端接口一致
    put("/note-presets") {
        val presets = call.receive<List<DesktopNotePreset>>()
        if (presets.any { it.content.isBlank() } || presets.distinctBy { it.id }.size != presets.size) {
            throw BadRequestException("Each preset needs its own id and content")
        }
        settingsStore.updatePreferences { it.copy(notePresets = presets) }
        call.respond(HttpStatusCode.OK, presets)
    }

    route("/assistant-tags") {
        post {
            val request = call.receive<DesktopAssistantTagRequest>()
            val tag = settingsStore.createAssistantTag(request.name.orEmpty())
            call.respond(HttpStatusCode.Created, tag)
        }

        put("/{id}") {
            val id = call.parameters["id"].toDesktopUuid("tagId")
            val request = call.receive<DesktopAssistantTagRequest>()
            val updated = settingsStore.renameAssistantTag(id, request.name.orEmpty())
            call.respond(HttpStatusCode.OK, updated)
        }

        delete("/{id}") {
            val id = call.parameters["id"].toDesktopUuid("tagId")
            val deleted = settingsStore.deleteAssistantTag(id)
            if (!deleted) throw NotFoundException("Tag not found")
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

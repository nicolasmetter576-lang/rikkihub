package me.rerere.rikkihub.web.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import kotlinx.serialization.json.encodeToStream
import me.rerere.rikkihub.utils.JsonInstant
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.delete
import io.ktor.server.routing.route
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkihub.data.character.PresetFormatException
import me.rerere.rikkihub.data.character.PresetImportReport
import me.rerere.rikkihub.data.character.savePresetImport
import me.rerere.rikkihub.data.character.undoPresetImport
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.data.ai.tavern.helperScripts
import me.rerere.rikkihub.data.ai.tavern.scriptItems
import kotlin.uuid.Uuid
import me.rerere.rikkihub.data.character.PresetPorting
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.projectAssistantForWeb

/**
 * SillyTavern Chat Completion 预设与助手互转的网页接口：
 *
 *   POST /assistants/import-preset?name=   body 是预设文件原文；预设成为一个新助手 → {assistant, report}
 *   GET  /assistants/{id}/export-preset    助手导出为预设 JSON 文件
 *
 * 导入保留原有正则开关，连接设置不会改动当前供应商。
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
fun Route.assistantPresetRoutes(settingsStore: SettingsStore, conversations: ConversationRepository? = null) {
    route("/assistants") {
        post("/import-preset") {
            val json = call.receiveTavernJson()
            val fileName = call.request.queryParameters["name"]?.removeSuffix(".json")?.trim().orEmpty()
            val imported = try {
                PresetPorting.import(json, fileName)
            } catch (e: PresetFormatException) {
                throw BadRequestException(e.message ?: "Unsupported preset file")
            }
            val operation = call.request.queryParameters["operation"]?.toUuid("operation") ?: Uuid.random()
            val assistant = try {
                settingsStore.savePresetImport(imported.assistant, operation)
            } catch (e: IllegalStateException) {
                if (operation !in settingsStore.settingsFlow.value.deletedAssistantIds) throw e
                throw CodedApiException(HttpStatusCode.Conflict, "IMPORT_UNDONE", "This import was undone")
            }
            val scripts = assistant.promptPreset.helperScripts.scriptItems().filterNot { it.folder }
            val receipt = buildJsonObject {
                put("assistant", projectAssistantForWeb(assistant))
                put("report", JsonObject(imported.report.webJson() + buildJsonObject {
                    put("scriptCount", scripts.size)
                    put("enabledScripts", if (assistant.tavernScriptsEnabled) scripts.count { it.enabled } else 0)
                }))
            }
            call.respondOutputStream(ContentType.Application.Json, HttpStatusCode.Created) {
                JsonInstant.encodeToStream(JsonObject.serializer(), receipt, this)
            }
        }

        get("/import-preset/{id}") {
            val id = call.parameters["id"].toUuid("assistantId")
            val settings = settingsStore.settingsFlow.value
            val saved = settings.assistants.find { it.id == id && it.presetImportReceipt != null }
            call.respond(buildJsonObject {
                put("undone", id in settings.deletedAssistantIds)
                if (saved != null) {
                    val scripts = saved.promptPreset.helperScripts.scriptItems().filterNot { it.folder }
                    put("id", saved.id.toString())
                    put("name", saved.name)
                    put("count", scripts.size)
                    put("active", if (saved.tavernScriptsEnabled) scripts.count { it.enabled } else 0)
                    put("enabled", saved.tavernScriptsEnabled)
                }
            })
        }

        if (conversations != null) delete("/import-preset/{id}") {
            val id = call.parameters["id"].toUuid("assistantId")
            if (!settingsStore.undoPresetImport(id,conversations)) throw CodedApiException(
                HttpStatusCode.Conflict, "IMPORT_IN_USE", "This assistant has been edited or used",
            )
            call.respond(HttpStatusCode.OK,buildJsonObject { put("ok",true) })
        }

        tavernDownload("/{id}/export-preset") {
            val id = call.parameters["id"].toUuid("assistantId")
            val assistant = settingsStore.settingsFlow.value.assistants.find { it.id == id }
                ?: throw NotFoundException("Assistant not found")
            val name = assistant.name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trim('.').ifEmpty { "preset" }.take(80) + ".json"
            call.response.header(HttpHeaders.ContentDisposition, attachmentHeader(name))
            var removed = false
            val export = PresetPorting.export(assistant) { removed = true }
            call.reportTavernExport(removed)
            call.respondOutputStream(ContentType.Application.Json) {
                JsonInstant.encodeToStream(JsonObject.serializer(), export, this)
            }
        }
    }
}

internal fun PresetImportReport.webJson(): JsonObject = buildJsonObject {
    put("promptCount", promptCount)
    put("regexScriptsDisabled", regexScriptsDisabled)
    put("samplingImported", JsonArray(samplingImported.map { JsonPrimitive(it) }))
    put("connectionKeysSkipped", JsonArray(connectionKeysSkipped.map { JsonPrimitive(it) }))
}

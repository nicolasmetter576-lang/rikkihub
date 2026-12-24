package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkihub.data.ai.mcp.McpServerConfig
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.replaceQuickMessage
import me.rerere.rikkihub.data.datastore.withQuickMessageEnabled
import me.rerere.rikkihub.data.model.QuickMessage
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.projectMcpServerForWeb
import me.rerere.rikkihub.web.toAssistantUuid
import kotlin.uuid.Uuid

fun Route.extensionRoutes(settingsStore: SettingsStore) {
    route("/quick-messages") {
        post {
            val assistantId = call.request.queryParameters["assistantId"]?.toAssistantUuid()
            val created = call.receive<QuickMessage>().copy(id = Uuid.random())
            settingsStore.update { settings ->
                val updated = settings.copy(quickMessages = settings.quickMessages + created)
                if (assistantId == null) updated else {
                    if (settings.assistants.none { it.id == assistantId }) throw NotFoundException("Assistant not found")
                    updated.withQuickMessageEnabled(assistantId, created.id, true)
                }
            }
            call.respond(HttpStatusCode.Created, created)
        }

        put("/{id}") {
            val id = call.parameters["id"].toUuid("quickMessageId")
            val replacement = call.receive<QuickMessage>().copy(id = id)
            settingsStore.update { settings ->
                if (settings.quickMessages.none { it.id == id }) throw NotFoundException("Quick message not found")
                settings.copy(quickMessages = settings.quickMessages.map { if (it.id == id) replacement else it })
            }
            call.respond(HttpStatusCode.OK, replacement)
        }

        // The drawer confirms a shared edit against both the text and the assistants displayed.
        patch("/{id}") {
            val id = call.parameters["id"].toUuid("quickMessageId")
            val change = call.receive<QuickMessageChange>()
            if (change.original.id != id || change.replacement?.id?.let { it != id } == true) {
                throw BadRequestException("Quick message id does not match the selected item")
            }
            settingsStore.update { settings ->
                settings.replaceQuickMessage(change.original, change.owners, change.replacement)
                    ?: throw ConflictException("Quick message or enabled assistants changed")
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        delete("/{id}") {
            val id = call.parameters["id"].toUuid("quickMessageId")
            settingsStore.update { settings ->
                if (settings.quickMessages.none { it.id == id }) throw NotFoundException("Quick message not found")
                settings.copy(quickMessages = settings.quickMessages.filterNot { it.id == id })
            }
            call.respond(HttpStatusCode.NoContent)
        }
    }

    // 批注选项连同顺序整份保存
    put("/note-presets") {
        val presets = call.receive<List<QuickMessage>>()
        if (presets.any { it.content.isBlank() } || presets.distinctBy { it.id }.size != presets.size) {
            throw BadRequestException("Each preset needs its own id and content")
        }
        settingsStore.update { it.copy(notePresets = presets) }
        call.respond(HttpStatusCode.OK, presets)
    }

    put("/assistants/{assistantId}/quick-messages/{id}") {
        val assistantId = call.parameters["assistantId"].toAssistantUuid()
        val messageId = call.parameters["id"].toUuid("quickMessageId")
        val request = call.receive<QuickMessageToggle>()
        settingsStore.update { settings ->
            if (settings.assistants.none { it.id == assistantId }) throw NotFoundException("Assistant not found")
            if (settings.quickMessages.none { it.id == messageId }) throw NotFoundException("Quick message not found")
            settings.withQuickMessageEnabled(assistantId, messageId, request.enabled)
        }
        call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
    }

    // 客户端回写掩码时保留服务端最新的 MCP 密钥。
    route("/mcp-servers") {
        post {
            val raw = call.receive<JsonObject>()
            val draft = parseMcpUpdate(raw)
            val id = Uuid.random()
            val created = draft.incoming.clone(id = id).let { created ->
                // Create has nothing to preserve — draft entries with null
                // (preserve) values are meaningless and become empty strings.
                when (created) {
                    is McpServerConfig.SseTransportServer -> created.copy(
                        commonOptions = created.commonOptions.copy(
                            headers = draft.headers?.map { it.name to it.newValue.orEmpty() }
                                ?: created.commonOptions.headers,
                        )
                    )
                    is McpServerConfig.StreamableHTTPServer -> created.copy(
                        commonOptions = created.commonOptions.copy(
                            headers = draft.headers?.map { it.name to it.newValue.orEmpty() }
                                ?: created.commonOptions.headers,
                        )
                    )
                }
            }
            settingsStore.update { settings ->
                settings.copy(mcpServers = settings.mcpServers + created)
            }
            call.respond(HttpStatusCode.Created, projectMcpServerForWeb(created))
        }

        put("/{id}") {
            val id = call.parameters["id"].toUuid("mcpServerId")
            val raw = call.receive<JsonObject>()
            val draft = parseMcpUpdate(raw)
            lateinit var merged: McpServerConfig
            settingsStore.update { settings ->
                val existing = settings.mcpServers.find { it.id == id }
                    ?: throw NotFoundException("MCP server not found")
                merged = mergeMcpServer(existing, draft)
                settings.copy(
                    mcpServers = settings.mcpServers.map { item -> if (item.id == id) merged else item },
                )
            }
            call.respond(HttpStatusCode.OK, projectMcpServerForWeb(merged))
        }

        delete("/{id}") {
            val id = call.parameters["id"].toUuid("mcpServerId")
            settingsStore.update { settings ->
                if (settings.mcpServers.none { it.id == id }) {
                    throw NotFoundException("MCP server not found")
                }
                settings.copy(
                    mcpServers = settings.mcpServers.filter { it.id != id },
                    assistants = settings.assistants.map { assistant ->
                        assistant.copy(mcpServers = assistant.mcpServers - id)
                    },
                )
            }
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

@Serializable
private data class QuickMessageToggle(val enabled: Boolean)

@Serializable
private data class QuickMessageChange(val original: QuickMessage, val owners: Set<Uuid>, val replacement: QuickMessage?)

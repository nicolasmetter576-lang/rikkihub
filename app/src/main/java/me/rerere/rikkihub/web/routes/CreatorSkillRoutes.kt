package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.creator.CreatorSkillAction
import me.rerere.rikkihub.data.creator.CreatorSkillRecord
import me.rerere.rikkihub.data.creator.CreatorSkillService
import me.rerere.rikkihub.data.creator.CreatorSkillState
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.web.ForbiddenException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.WebAuthConfig
import me.rerere.rikkihub.web.canAccessConversationDetails
import me.rerere.rikkihub.web.dto.PagedResult
import me.rerere.rikkihub.web.dto.toListDto

@Serializable
private data class RecordSummary(
    val id: String,
    val assistantId: String,
    val conversationId: String,
    val branch: String,
    val status: String,
    val updatedAt: Long,
    val revision: Long,
)

@Serializable
private data class SkillStatus(
    val enabled: Boolean,
    val legacyVisible: Boolean,
    val access: Boolean,
    val revision: Long,
    val records: List<RecordSummary>,
)

@Serializable
private data class SkillResponse(val status: SkillStatus, val record: CreatorSkillRecord?)

private fun CreatorSkillState.status(access: Boolean) = SkillStatus(
    enabled, legacyVisible, access, if (access) revision else 0L,
    if (access) records.map {
        RecordSummary(it.id, it.assistantId, it.conversationId, it.branch, it.status, it.updatedAt, it.revision)
    } else emptyList(),
)

private fun CreatorSkillState.webRecord(id: String): CreatorSkillRecord? {
    val record = records.firstOrNull { it.id == id } ?: return null
    return record.copy(proposals = record.proposals.map { proposal ->
        proposal.copy(diff = proposal.diff.map { if (it.secret) it.copy(before = null, after = null) else it })
    })
}

internal fun Route.creatorSkillRoutes(
    service: CreatorSkillService,
    conversations: ConversationRepository,
    authConfig: () -> WebAuthConfig,
) {
    fun ApplicationCall.requireAccess() {
        if (!canAccessConversationDetails(authConfig())) throw ForbiddenException("Creator skill requires access to conversation details")
    }

    route("/creator/skill") {
        get("/status") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val state = service.state.first { it.revision > 0 }
            call.respond(state.status(call.canAccessConversationDetails(authConfig())))
        }
        get("/history") {
            call.requireAccess()
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val state = service.state.first { it.revision > 0 }
            call.requireAccess()
            call.respond(state.records.associate { it.id to it.prompt.ifBlank { it.quote }.take(80) })
        }
        get("/legacy") {
            call.requireAccess()
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0
            if (offset < 0) throw BadRequestException("Invalid offset")
            if (!service.state.first { it.revision > 0 }.legacyVisible) throw NotFoundException("No legacy conversations")
            val page = conversations.getConversationsOfAssistantPage(CreatorAssistantDefinition.ID, offset, 30)
            call.requireAccess()
            call.respond(PagedResult(page.items.map { it.toListDto() }, page.nextOffset))
        }
        get("/{id}") {
            call.requireAccess()
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val id = call.parameters["id"].orEmpty()
            val state = service.state.first { it.revision > 0 }
            call.requireAccess()
            call.respond(state.webRecord(id) ?: throw NotFoundException("Configuration record not found"))
        }
        post {
            call.requireAccess()
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val request = try {
                call.receive<CreatorSkillAction>()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw BadRequestException("Invalid configuration action")
            }
            call.requireAccess()
            val state = try {
                service.act(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                throw BadRequestException(e.message.orEmpty().take(500))
            } catch (e: IllegalStateException) {
                throw CodedApiException(HttpStatusCode.Conflict, "CREATOR_SKILL_CHANGED", e.message.orEmpty().take(500))
            }
            call.requireAccess()
            call.respond(SkillResponse(state.status(true), state.webRecord(request.id)))
        }
    }
}

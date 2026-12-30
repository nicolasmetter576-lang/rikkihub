package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.BackgroundKeepAliveState
import me.rerere.rikkihub.service.BackgroundShellManager
import me.rerere.rikkihub.service.BackgroundTaskAccessDeniedException
import me.rerere.rikkihub.service.BackgroundTaskEvent
import me.rerere.rikkihub.service.BackgroundTaskNotFoundException
import me.rerere.rikkihub.service.BackgroundTaskSummary
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ForbiddenException
import me.rerere.rikkihub.web.NotFoundException

@Serializable
data class BackgroundTaskDto(
    val taskId: String,
    val conversationId: String,
    val workspaceId: String,
    val workspaceName: String,
    val toolCallId: String? = null,
    val cwd: String = "",
    val logPath: String,
    val status: String,
    val exitCode: Int? = null,
    val terminationReason: String? = null,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val logTruncated: Boolean = false,
    val droppedBytes: Long = 0L,
    val stillAlivePid: Int? = null,
    val errorCode: String? = null,
    val liveInProcess: Boolean = false,
)

@Serializable
data class BackgroundKeepAliveDto(
    val state: String,
    val runningCount: Int = 0,
    val reason: String? = null,
)

@Serializable
data class BackgroundTasksResponseDto(
    val tasks: List<BackgroundTaskDto>,
    val keepAlive: BackgroundKeepAliveDto,
)

@Serializable
data class BackgroundTaskLogResponseDto(
    val task: BackgroundTaskDto,
    val output: String,
    val nextOffset: Long,
    val skippedBytes: Long,
    val totalBytes: Long,
    val logTruncated: Boolean,
    val droppedBytes: Long,
    val truncationNotice: String? = null,
)

@Serializable
data class BackgroundTaskStopResponseDto(
    val task: BackgroundTaskDto,
    val confirmed: Boolean,
    val alreadyFinished: Boolean,
)

@Serializable
data class BackgroundTaskSseEvent(
    val conversationId: String,
    val kind: String,
    val task: BackgroundTaskDto? = null,
    val taskIds: List<String>? = null,
)

internal fun BackgroundTaskSummary.toDto(): BackgroundTaskDto = BackgroundTaskDto(
    taskId = taskId,
    conversationId = conversationId,
    workspaceId = workspaceId,
    workspaceName = workspaceName,
    toolCallId = toolCallId,
    cwd = cwd,
    logPath = logPath,
    status = status.wireName,
    exitCode = exitCode,
    terminationReason = terminationReason,
    startedAt = startedAt,
    finishedAt = finishedAt,
    logTruncated = logTruncated,
    droppedBytes = droppedBytes,
    stillAlivePid = stillAlivePid,
    errorCode = errorCode,
    liveInProcess = liveInProcess,
)

internal fun BackgroundKeepAliveState.toDto(): BackgroundKeepAliveDto = when (this) {
    is BackgroundKeepAliveState.Idle -> BackgroundKeepAliveDto(state = "idle")
    is BackgroundKeepAliveState.Active -> BackgroundKeepAliveDto(state = "active", runningCount = runningCount)
    is BackgroundKeepAliveState.Restricted -> BackgroundKeepAliveDto(state = "restricted", reason = reason)
    is BackgroundKeepAliveState.TimedOut -> BackgroundKeepAliveDto(state = "timed_out")
}

internal fun BackgroundTaskEvent.toSseDto(): BackgroundTaskSseEvent = when (this) {
    is BackgroundTaskEvent.Updated -> BackgroundTaskSseEvent(
        conversationId = conversationId,
        kind = "updated",
        task = task.toDto(),
    )
    is BackgroundTaskEvent.Removed -> BackgroundTaskSseEvent(
        conversationId = conversationId,
        kind = "removed",
        taskIds = taskIds,
    )
}

/**
 * Mounted inside authenticated `route("/conversations")`. Every endpoint verifies the conversation
 * exists and is not soft-deleted, and checks task ownership inside [BackgroundShellManager].
 */
fun Route.backgroundTaskRoutes(
    conversationRepo: ConversationRepository,
    backgroundShellManager: BackgroundShellManager,
) {
    get("/{id}/background-tasks") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val conversationId = call.parameters["id"].toUuid("conversation id")
        if (!conversationRepo.existsConversationById(conversationId)) {
            throw NotFoundException("Conversation not found")
        }
        val tasks = backgroundShellManager.listTasks(conversationId).map { it.toDto() }
        val keepAlive = backgroundShellManager.keepAliveState.value.toDto()
        call.respond(HttpStatusCode.OK, BackgroundTasksResponseDto(tasks = tasks, keepAlive = keepAlive))
    }

    get("/{id}/background-tasks/{taskId}/log") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val conversationId = call.parameters["id"].toUuid("conversation id")
        if (!conversationRepo.existsConversationById(conversationId)) {
            throw NotFoundException("Conversation not found")
        }
        val taskId = call.parameters["taskId"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing taskId")
        val offsetParam = call.request.queryParameters["offset"]
        val offset = if (offsetParam == null) {
            0L
        } else {
            offsetParam.toLongOrNull()?.takeIf { it >= 0L }
                ?: throw BadRequestException("offset must be a non-negative integer")
        }
        val maxBytesParam = call.request.queryParameters["maxBytes"]
        val maxBytes = if (maxBytesParam == null) {
            BackgroundShellManager.MAX_PANEL_LOG_CHUNK_BYTES
        } else {
            val parsed = maxBytesParam.toIntOrNull()
                ?: throw BadRequestException("maxBytes must be a positive integer")
            if (parsed <= 0) throw BadRequestException("maxBytes must be a positive integer")
            parsed.coerceAtMost(BackgroundShellManager.MAX_PANEL_LOG_CHUNK_BYTES)
        }
        val view = try {
            backgroundShellManager.readLogChunkForPanel(
                conversationId = conversationId,
                taskId = taskId,
                offset = offset,
                maxBytes = maxBytes,
            )
        } catch (e: BackgroundTaskNotFoundException) {
            throw NotFoundException(e.message ?: "Background task not found")
        } catch (e: BackgroundTaskAccessDeniedException) {
            throw ForbiddenException(e.message ?: "Access denied")
        } catch (e: IllegalArgumentException) {
            throw BadRequestException(e.message ?: "Invalid request")
        }
        call.respond(
            HttpStatusCode.OK,
            BackgroundTaskLogResponseDto(
                task = view.task.toDto(),
                output = view.output,
                nextOffset = view.nextOffset,
                skippedBytes = view.skippedBytes,
                totalBytes = view.totalBytes,
                logTruncated = view.logTruncated,
                droppedBytes = view.droppedBytes,
                truncationNotice = view.truncationNotice,
            ),
        )
    }

    post("/{id}/background-tasks/{taskId}/stop") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val conversationId = call.parameters["id"].toUuid("conversation id")
        if (!conversationRepo.existsConversationById(conversationId)) {
            throw NotFoundException("Conversation not found")
        }
        val taskId = call.parameters["taskId"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Missing taskId")
        val result = try {
            backgroundShellManager.stopByUser(conversationId, taskId)
        } catch (e: BackgroundTaskNotFoundException) {
            throw NotFoundException(e.message ?: "Background task not found")
        } catch (e: BackgroundTaskAccessDeniedException) {
            throw ForbiddenException(e.message ?: "Access denied")
        } catch (e: IllegalArgumentException) {
            throw BadRequestException(e.message ?: "Invalid request")
        }
        call.respond(
            HttpStatusCode.OK,
            BackgroundTaskStopResponseDto(
                task = result.task.toDto(),
                confirmed = result.confirmed,
                alreadyFinished = result.alreadyFinished,
            ),
        )
    }
}

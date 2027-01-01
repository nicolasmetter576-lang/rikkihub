package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceLocalConversion
import me.rerere.rikkihub.data.workspace.WorkspacePreviewExpiredException
import me.rerere.rikkihub.data.workspace.WorkspaceTransferAlreadyRunningException
import me.rerere.rikkihub.data.workspace.WorkspaceTransferState
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.runWhileAuthValid
import me.rerere.workspace.ssh.FolderTransferException
import me.rerere.workspace.ssh.PushbackMode
import me.rerere.workspace.ssh.SshAuthenticationException
import me.rerere.workspace.ssh.SshHostKeyChangedException
import me.rerere.workspace.ssh.SshHostKeyUntrustedException
import me.rerere.workspace.ssh.SshOperationException
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class ConvertLocalStartRequest(val excludeNodeModules: Boolean = true)

@Serializable
private data class PushbackPreviewRequest(val mode: String = "sync_only")

/** [unchecked] holds the preview items' `id`s the user left unticked. */
@Serializable
private data class PushbackStartRequest(val previewId: String, val unchecked: List<String> = emptyList())

@Serializable
private data class RemoteReconnectRequest(val skipPushback: Boolean = false)

/**
 * Convert a PC-bound workspace to local, sync a converted one back, and reconnect it (App and Web share the same
 * service-level task, see [WorkspaceLocalConversion]). Mounted inside `/workspaces`.
 *
 *   POST   /{id}/convert-local/preflight
 *   POST   /{id}/convert-local/start      {excludeNodeModules}
 *   POST   /{id}/convert-local/cancel
 *   DELETE /{id}/convert-local            abandon a stopped conversion
 *   GET    /{id}/convert-local/events     SSE `state`: the task's [WorkspaceTransferState], `null` when there is none
 *   POST   /{id}/pushback/preview         {mode: "sync_only" | "sync_and_reconnect"}
 *   POST   /{id}/pushback/start           {previewId, unchecked: [item id]}
 *   POST   /{id}/pushback/cancel
 *   DELETE /{id}/pushback                 dismiss the finished task's result
 *   GET    /{id}/pushback/events          SSE `state`, as above
 *   POST   /{id}/remote/reconnect         {skipPushback}: 409 LOCAL_CHANGES when the phone has changes and skipPushback is false
 */
internal fun Route.workspaceLocalTransferRoutes(workspaceRepository: WorkspaceRepository, conversion: WorkspaceLocalConversion) {
    suspend fun RoutingContext.workspace(): WorkspaceEntity {
        val id = call.parameters["id"]?.takeIf { it.isNotBlank() } ?: throw BadRequestException("Missing workspace id")
        val ws = workspaceRepository.getById(id) ?: throw NotFoundException("Workspace not found")
        if (ws.isSandbox) {
            throw BadRequestException("Local transfer is not supported for cloud sandbox workspaces")
        }
        return ws
    }

    fun Route.stateEvents(kind: WorkspaceTransferState.Kind) {
        // Validation runs in handle(): once the SSE handler starts, the status line is committed.
        handle { workspace() }
        sse {
            val id = call.parameters["id"] ?: return@sse
            heartbeat { period = 15.seconds }
            runWhileAuthValid {
                conversion.states
                    .map { states -> states[id]?.takeIf { it.kind == kind } }
                    .distinctUntilChanged()
                    .collect { state -> send(data = JsonInstant.encodeToString(state), event = "state") }
            }
        }
    }

    route("/{id}/convert-local") {
        post("/preflight") {
            val ws = workspace()
            call.respond(mapTransferErrors { conversion.preflight(ws.id) })
        }
        post("/start") {
            val ws = workspace()
            val request = call.receive<ConvertLocalStartRequest>()
            call.respond(HttpStatusCode.Accepted, mapTransferErrors { conversion.startConversion(ws.id, request.excludeNodeModules) })
        }
        post("/cancel") {
            val ws = workspace()
            conversion.cancel(ws.id)
            call.respond(HttpStatusCode.NoContent)
        }
        delete {
            val ws = workspace()
            mapTransferErrors { conversion.abandonConversion(ws.id) }
            call.respond(HttpStatusCode.NoContent)
        }
        route("/events") { stateEvents(WorkspaceTransferState.Kind.CONVERT) }
    }

    route("/{id}/pushback") {
        post("/preview") {
            val ws = workspace()
            val mode = when (call.receive<PushbackPreviewRequest>().mode.lowercase()) {
                "sync_only" -> PushbackMode.SYNC_ONLY
                "sync_and_reconnect" -> PushbackMode.SYNC_AND_RECONNECT
                else -> throw BadRequestException("mode must be sync_only or sync_and_reconnect")
            }
            call.respond(mapTransferErrors { conversion.previewPushback(ws.id, mode) })
        }
        post("/start") {
            val ws = workspace()
            val request = call.receive<PushbackStartRequest>()
            call.respond(
                HttpStatusCode.Accepted,
                mapTransferErrors { conversion.startPushback(ws.id, request.previewId, request.unchecked.toSet()) },
            )
        }
        post("/cancel") {
            val ws = workspace()
            conversion.cancel(ws.id)
            call.respond(HttpStatusCode.NoContent)
        }
        delete {
            val ws = workspace()
            conversion.clearFinished(ws.id)
            call.respond(HttpStatusCode.NoContent)
        }
        route("/events") { stateEvents(WorkspaceTransferState.Kind.PUSHBACK) }
    }

    post("/{id}/remote/reconnect") {
        val ws = workspace()
        if (ws.remoteEnabled) throw BadRequestException("Workspace is already bound to the PC")
        val request = call.receive<RemoteReconnectRequest>()
        mapTransferErrors {
            val changed = conversion.hasLocalChanges(ws.id)
            if (changed && !request.skipPushback) {
                throw CodedApiException(HttpStatusCode.Conflict, "LOCAL_CHANGES", "The phone has changes that are not on the PC yet")
            }
            // Nothing new on the phone: the PC already has everything, so the phone copy is dropped.
            conversion.reconnect(ws.id, discardLocalCopy = !changed)
        }
        call.respond(HttpStatusCode.NoContent)
    }
}

private suspend fun <T> mapTransferErrors(block: suspend () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: CodedApiException) {
    throw e
} catch (_: WorkspaceTransferAlreadyRunningException) {
    throw CodedApiException(HttpStatusCode.Conflict, "TRANSFER_RUNNING", "A conversion or sync is already running for this workspace")
} catch (_: WorkspacePreviewExpiredException) {
    throw CodedApiException(HttpStatusCode.Conflict, "PREVIEW_EXPIRED", "The sync preview expired, preview again")
} catch (e: FolderTransferException) {
    throw when (e.reason) {
        FolderTransferException.Reason.REMOTE_ROOT_MISSING ->
            CodedApiException(HttpStatusCode.NotFound, "SSH_PATH_NOT_FOUND", e.message ?: "The PC folder no longer exists")
        FolderTransferException.Reason.CONNECTION_LOST ->
            CodedApiException(HttpStatusCode.BadGateway, "SSH_CONNECTION_FAILED", e.message ?: "The connection to the PC was lost")
        FolderTransferException.Reason.NO_SPACE ->
            CodedApiException(HttpStatusCode.InsufficientStorage, "NO_SPACE", e.message ?: "Not enough space on the phone")
    }
} catch (e: SshHostKeyUntrustedException) {
    throw CodedApiException(HttpStatusCode.Conflict, "SSH_HOST_KEY_UNTRUSTED", e.message ?: "Host key not yet trusted")
} catch (e: SshHostKeyChangedException) {
    throw CodedApiException(HttpStatusCode.Conflict, "SSH_HOST_KEY_CHANGED", e.message ?: "Host key changed")
} catch (e: SshAuthenticationException) {
    throw CodedApiException(HttpStatusCode.BadRequest, "SSH_AUTH_FAILED", e.message ?: "SSH authentication failed")
} catch (e: SshOperationException) {
    throw CodedApiException(HttpStatusCode.BadGateway, "SSH_CONNECTION_FAILED", e.message ?: "SSH connection failed")
} catch (_: IOException) {
    throw CodedApiException(HttpStatusCode.BadGateway, "SSH_CONNECTION_FAILED", "SSH connection failed")
} catch (e: NoSuchElementException) {
    throw NotFoundException(e.message ?: "Workspace not found")
} catch (e: IllegalArgumentException) {
    throw BadRequestException(e.message ?: "Invalid request")
} catch (e: IllegalStateException) {
    throw BadRequestException(e.message ?: "Invalid request")
}

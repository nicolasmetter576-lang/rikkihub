package me.rerere.rikkihub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.cli.AcpSessionManager
import me.rerere.rikkihub.data.cli.AgyGuardConfig
import me.rerere.rikkihub.data.cli.AgyGuardConfigStore
import me.rerere.rikkihub.data.cli.WorkspaceAgentDescriptor
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.WebAuthConfig
import me.rerere.rikkihub.web.requireCliControlAllowed

@Serializable
data class WorkspaceAgyGuardResponse(
    val workspaceId: String,
    val config: AgyGuardConfig,
    val curlAvailable: Boolean,
    val workspaceAgents: List<WorkspaceAgentDescriptor> = emptyList(),
    val deniedCount: Int = 0,
)

fun Route.workspaceAgyGuardRoutes(
    workspaceRepository: WorkspaceRepository,
    chatService: ChatService,
    settingsStore: SettingsStore,
    acpSessionManager: AcpSessionManager? = null,
    authConfigProvider: (() -> WebAuthConfig)? = null,
) {
    fun resolveAuthConfig(): WebAuthConfig = authConfigProvider?.invoke() ?: run {
        val current = settingsStore.settingsFlow.value
        WebAuthConfig(
            jwtEnabled = current.webServerJwtEnabled,
            accessPassword = current.webServerAccessPassword,
            requireHttps = current.webServerHttpsEnabled,
            localhostOnly = false,
        )
    }

    val configStore = acpSessionManager?.guardConfigStore ?: AgyGuardConfigStore()
    val profileStore = acpSessionManager?.profileStore

    fun Route.installGuardHandlers(resolveHostId: (io.ktor.server.application.ApplicationCall) -> String) {
        suspend fun requireHostDir(id: String): java.io.File {
            val isStandaloneShared = id == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID
            if (isStandaloneShared) {
                if (!workspaceRepository.rootfsReady(id)) {
                    throw NotFoundException("Shared Linux runtime is not installed")
                }
                return workspaceRepository.localWorkspaceDir(id)
                    ?: throw NotFoundException("Shared runtime directory unavailable")
            }
            val workspace = workspaceRepository.getById(id)
                ?: throw NotFoundException("Workspace not found")
            if (workspace.remoteEnabled) {
                throw BadRequestException("CLI guard is not supported for remote SSH workspaces")
            }
            return workspaceRepository.localWorkspaceDir(id)
                ?: throw NotFoundException("Workspace directory unavailable")
        }

        get {
            val id = resolveHostId(call)
            val wsDir = requireHostDir(id)
            val filesDir = workspaceRepository.localFilesDir(id)
            val config = withContext(Dispatchers.IO) { configStore.load(wsDir) }
            val logs = withContext(Dispatchers.IO) { configStore.readLogs(wsDir) }
            val curlAvailable = workspaceRepository.hasRootfsCurl(id)
            val agents = withContext(Dispatchers.IO) {
                profileStore?.scanWorkspaceAgents(filesDir, null).orEmpty()
            }
            call.respond(
                WorkspaceAgyGuardResponse(
                    workspaceId = id,
                    config = config,
                    curlAvailable = curlAvailable,
                    workspaceAgents = agents,
                    deniedCount = logs.size,
                ),
            )
        }

        put {
            requireCliControlAllowed(resolveAuthConfig())
            val id = resolveHostId(call)
            val wsDir = requireHostDir(id)
            val body = call.receive<AgyGuardConfig>()
            val saved = withContext(Dispatchers.IO) { configStore.save(wsDir, body) }
            val filesDir = workspaceRepository.localFilesDir(id)
            val logs = withContext(Dispatchers.IO) { configStore.readLogs(wsDir) }
            val curlAvailable = workspaceRepository.hasRootfsCurl(id)
            val agents = withContext(Dispatchers.IO) {
                profileStore?.scanWorkspaceAgents(filesDir, null).orEmpty()
            }
            call.respond(
                WorkspaceAgyGuardResponse(
                    workspaceId = id,
                    config = saved,
                    curlAvailable = curlAvailable,
                    workspaceAgents = agents,
                    deniedCount = logs.size,
                ),
            )
        }

        post("/selftest") {
            requireCliControlAllowed(resolveAuthConfig())
            val id = resolveHostId(call)
            requireHostDir(id)
            val report = chatService.runAgyGuardSelfTest(id)
            call.respond(HttpStatusCode.OK, report)
        }

        get("/logs") {
            val id = resolveHostId(call)
            val wsDir = requireHostDir(id)
            val logs = withContext(Dispatchers.IO) { configStore.readLogs(wsDir) }
            call.respond(HttpStatusCode.OK, logs)
        }

        delete("/logs") {
            requireCliControlAllowed(resolveAuthConfig())
            val id = resolveHostId(call)
            val wsDir = requireHostDir(id)
            withContext(Dispatchers.IO) { configStore.clearLogs(wsDir) }
            call.respond(HttpStatusCode.OK, mapOf("status" to "cleared"))
        }
    }

    route("/workspaces/{id}/agy-guard") {
        installGuardHandlers { call ->
            call.parameters["id"]?.takeIf { it.isNotBlank() }
                ?: throw BadRequestException("Missing workspace id")
        }
    }

    route("/workspace-runtimes/shared/agy-guard") {
        installGuardHandlers { me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID }
    }
}

package me.rerere.rikkihub.web.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import me.rerere.lansync.DeviceId
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.db.entity.LanSyncFolderEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.lansync.LanSyncManager
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.guessWebFileMime
import me.rerere.rikkihub.web.runWhileAuthValid
import me.rerere.workspace.LanSyncVersions
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlin.time.Duration.Companion.seconds

@Serializable
internal data class LanSyncDeviceDto(val id: String, val name: String, val addresses: List<String>, val paused: Boolean, val online: Boolean)

@Serializable
internal data class LanSyncPendingDeviceDto(val id: String, val name: String)

@Serializable
internal data class LanSyncPendingFolderDto(val deviceId: String, val deviceName: String, val folderId: String, val label: String)

@Serializable
internal data class LanSyncSettingsDto(
    val enabled: Boolean,
    val keepAlive: Boolean,
    val deviceName: String,
    val deviceId: String?,
    val running: Boolean,
    val onLocalNetwork: Boolean,
    val missingPermission: Boolean,
    val listenError: String?,
)

@Serializable
internal data class LanSyncStateDto(
    val settings: LanSyncSettingsDto,
    val devices: List<LanSyncDeviceDto>,
    val pendingDevices: List<LanSyncPendingDeviceDto>,
    val pendingFolders: List<LanSyncPendingFolderDto>,
    val sharedWorkspaceIds: List<String>,
)

@Serializable
private data class LanSyncSettingsPatch(val enabled: Boolean? = null, val keepAlive: Boolean? = null, val deviceName: String? = null)

@Serializable
private data class LanSyncDeviceRequest(val name: String = "", val addresses: List<String>? = null, val paused: Boolean? = null)

@Serializable
private data class LanSyncAcceptFolderRequest(val deviceId: String, val workspaceId: String, val label: String = "")

@Serializable
internal data class LanSyncFolderDto(
    val folderId: String,
    val label: String,
    val type: String,
    val devices: List<String>,
    val paused: Boolean,
    val syncMode: String,
    val syncIntervalMinutes: Int,
    val lastSyncedAt: Long?,
)

@Serializable
internal data class LanSyncFolderStatusDto(
    val state: String,
    val needFiles: Int,
    val needBytes: Long,
    val failed: Map<String, String>,
    val deferred: Int,
    val error: String?,
    val syncing: Boolean,
    val watchLimited: Boolean,
)

@Serializable
internal data class LanSyncWorkspaceDto(
    val remote: Boolean,
    val folder: LanSyncFolderDto?,
    val status: LanSyncFolderStatusDto?,
    val conflicts: Int,
    val supportsResolve: Boolean,
)

@Serializable
private data class LanSyncFolderPatch(
    val type: String? = null,
    val devices: List<String>? = null,
    val paused: Boolean? = null,
    val syncMode: String? = null,
    val syncIntervalMinutes: Int? = null,
)

@Serializable
private data class LanSyncSyncNowResponse(val result: String)

@Serializable
internal data class LanSyncPendingDto(val devices: List<LanSyncPendingDeviceDto>, val folders: List<LanSyncPendingFolderDto>)

@Serializable
internal data class LanSyncVersionDto(val path: String, val savedAt: Long, val size: Long, val name: String)

@Serializable
private data class LanSyncRestoreRequest(val name: String)

@Serializable
private data class LanSyncResolveRequest(
    val action: LanSyncVersions.Action,
    val name: String,
    val expectedRevision: String? = null,
    val sourceRevision: String? = null,
)

/**
 * LAN sync (Syncthing BEP), the same [LanSyncManager] the App's pages use. Paths are under `/api`.
 *
 *   GET    /lansync/settings                  settings, this device's ID, devices, pending requests
 *   PUT    /lansync/settings                  {enabled?, keepAlive?, deviceName?}
 *   GET    /lansync/devices
 *   POST   /lansync/devices/{deviceId}        {name, addresses?, paused?}: pair or edit
 *   DELETE /lansync/devices/{deviceId}        unpair (it leaves every folder)
 *   GET    /lansync/pending
 *   POST   /lansync/pending/devices/{deviceId}/accept|ignore
 *   POST   /lansync/pending/folders/{folderId}/accept  {deviceId, workspaceId, label}
 *   POST   /lansync/pending/folders/{folderId}/ignore  {deviceId}
 *   GET    /lansync/events                    SSE `state`: the GET /lansync/settings body whenever it changes
 *   GET    /workspaces/{id}/lansync           folder, status, conflict count (folder null when not shared)
 *   POST   /workspaces/{id}/lansync           share the workspace
 *   PUT    /workspaces/{id}/lansync           {type?, devices?, paused?, syncMode?, syncIntervalMinutes?}
 *   DELETE /workspaces/{id}/lansync           stop sharing (files stay)
 *   POST   /workspaces/{id}/lansync/sync-now  {result: complete | scanned | no_peer | timeout | disabled | busy}
 *   GET    /workspaces/{id}/lansync/conflicts conflict copies, as workspace paths
 *   GET    /workspaces/{id}/lansync/versions  sync backups, newest first
 *   GET    /workspaces/{id}/lansync/versions/content?name=...  raw bytes and X-File-Revision
 *   POST   /workspaces/{id}/lansync/versions/restore {name}
 *   POST   /workspaces/{id}/lansync/resolve   {action: keep | replace | restore, name, expectedRevision?, sourceRevision?}
 */
internal fun Route.lanSyncRoutes(manager: LanSyncManager, workspaceRepository: WorkspaceRepository) {
    suspend fun RoutingContext.workspace(): WorkspaceEntity {
        val id = call.parameters["id"]?.takeIf { it.isNotBlank() } ?: throw BadRequestException("Missing workspace id")
        return workspaceRepository.getById(id) ?: throw NotFoundException("Workspace not found")
    }

    route("/lansync") {
        get("/settings") { call.respond(manager.freshState().toDto()) }
        put("/settings") {
            val patch = call.receive<LanSyncSettingsPatch>()
            patch.enabled?.let { manager.setEnabled(it) }
            patch.keepAlive?.let { manager.setKeepAlive(it) }
            patch.deviceName?.let { name ->
                if (name.isBlank()) throw BadRequestException("deviceName must not be blank")
                manager.setDeviceName(name)
            }
            call.respond(manager.freshState().toDto())
        }
        get("/devices") { call.respond(manager.freshState().toDto().devices) }
        post("/devices/{deviceId}") {
            val deviceId = call.parameters["deviceId"].orEmpty()
            val request = call.receive<LanSyncDeviceRequest>()
            badRequestOn {
                manager.saveDevice(deviceId, request.name, request.addresses ?: listOf("dynamic"))
                request.paused?.let { manager.setDevicePaused(DeviceId.parse(deviceId).toString(), it) }
            }
            call.respond(HttpStatusCode.NoContent)
        }
        delete("/devices/{deviceId}") {
            manager.removeDevice(call.parameters["deviceId"].orEmpty())
            call.respond(HttpStatusCode.NoContent)
        }
        get("/pending") {
            val dto = manager.freshState().toDto()
            call.respond(LanSyncPendingDto(dto.pendingDevices, dto.pendingFolders))
        }
        post("/pending/devices/{deviceId}/accept") {
            val deviceId = call.parameters["deviceId"].orEmpty()
            val name = manager.freshState().pendingDevices[deviceId].orEmpty()
            badRequestOn { manager.saveDevice(deviceId, name) }
            call.respond(HttpStatusCode.NoContent)
        }
        post("/pending/devices/{deviceId}/ignore") {
            manager.ignoreDevice(call.parameters["deviceId"].orEmpty())
            call.respond(HttpStatusCode.NoContent)
        }
        post("/pending/folders/{folderId}/accept") {
            val folderId = call.parameters["folderId"].orEmpty()
            val request = call.receive<LanSyncAcceptFolderRequest>()
            badRequestOn {
                val state = manager.freshState()
                if (state.devices.none { it.deviceId == request.deviceId }) {
                    manager.saveDevice(request.deviceId, state.pendingFolders.firstOrNull { it.deviceId == request.deviceId }?.deviceName.orEmpty())
                }
                manager.acceptFolder(request.deviceId, folderId, request.label, request.workspaceId)
            }
            call.respond(HttpStatusCode.NoContent)
        }
        post("/pending/folders/{folderId}/ignore") {
            val request = call.receive<Map<String, String>>()
            manager.ignoreFolder(request["deviceId"] ?: throw BadRequestException("Missing deviceId"), call.parameters["folderId"].orEmpty())
            call.respond(HttpStatusCode.NoContent)
        }
        sse("/events") {
            heartbeat { period = 15.seconds }
            manager.hold().use {
                runWhileAuthValid {
                    manager.state.map { it.toDto() }.distinctUntilChanged()
                        .collect { send(data = JsonInstant.encodeToString(it), event = "state") }
                }
            }
        }
    }

    route("/workspaces/{id}/lansync") {
        get {
            val ws = workspace()
            call.respond(workspaceDto(manager, ws))
        }
        post {
            val ws = workspace()
            badRequestOn { manager.shareWorkspace(ws.id) }
            call.respond(HttpStatusCode.Created, workspaceDto(manager, ws))
        }
        put {
            val ws = workspace()
            val patch = call.receive<LanSyncFolderPatch>()
            if (manager.freshState().folderFor(ws.id) == null) throw NotFoundException("This workspace is not shared")
            badRequestOn {
                manager.updateFolder(ws.id) { folder ->
                    folder.copy(
                        type = patch.type ?: folder.type,
                        deviceIds = patch.devices?.let { devices -> JsonInstant.encodeToString(devices.map { DeviceId.parse(it).toString() }.distinct()) } ?: folder.deviceIds,
                        paused = patch.paused ?: folder.paused,
                        syncMode = patch.syncMode ?: folder.syncMode,
                        syncIntervalMinutes = patch.syncIntervalMinutes ?: folder.syncIntervalMinutes,
                    )
                }
            }
            call.respond(workspaceDto(manager, ws))
        }
        delete {
            val ws = workspace()
            manager.unshareWorkspace(ws.id)
            call.respond(HttpStatusCode.NoContent)
        }
        post("/sync-now") {
            val ws = workspace()
            call.respond(LanSyncSyncNowResponse(manager.syncNow(ws.id).name.lowercase()))
        }
        get("/conflicts") {
            val ws = workspace()
            call.respond(manager.conflicts(ws.id))
        }
        get("/versions") {
            val ws = workspace()
            call.respond(manager.versions(ws.id).map { LanSyncVersionDto(it.path, it.savedAt, it.size, it.name) })
        }
        get("/versions/content") {
            val ws = workspace()
            val name = call.request.queryParameters["name"] ?: throw BadRequestException("Missing version name")
            workspaceFileApiOperation {
                manager.withVersionContent(ws.id, name) { version, input, revision ->
                    val fileName = version.path.substringAfterLast('/')
                    val encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20")
                    call.response.header("Content-Disposition", "attachment; filename*=UTF-8''$encoded")
                    call.response.header("Cache-Control", "no-store")
                    call.response.header("X-File-Revision", revision)
                    call.respondOutputStream(ContentType.parse(guessWebFileMime(fileName)), contentLength = version.size) {
                        withContext(Dispatchers.IO) {
                            input.copyTo(this@respondOutputStream)
                        }
                    }
                }
            }
        }
        post("/versions/restore") {
            val ws = workspace()
            val request = call.receive<LanSyncRestoreRequest>()
            badRequestOn { manager.restoreVersion(ws.id, request.name) }
            call.respond(HttpStatusCode.NoContent)
        }
        post("/resolve") {
            val ws = workspace()
            val request = call.receive<LanSyncResolveRequest>()
            val result = workspaceFileApiOperation {
                manager.resolve(ws.id, request.action, request.name, request.expectedRevision, request.sourceRevision)
            }
            call.respond(result)
        }
    }
}

private inline fun <T> badRequestOn(block: () -> T): T = try {
    block()
} catch (e: IllegalArgumentException) {
    throw BadRequestException(e.message ?: "Invalid request")
}

private fun LanSyncManager.State.toDto() = LanSyncStateDto(
    settings = LanSyncSettingsDto(
        enabled = settings?.enabled == true,
        keepAlive = settings?.keepAlive == true,
        deviceName = settings?.deviceName.orEmpty(),
        deviceId = deviceId,
        running = running,
        onLocalNetwork = onLocalNetwork,
        missingPermission = missingPermission,
        listenError = engine.listenError,
    ),
    devices = devices.map { device ->
        LanSyncDeviceDto(
            id = device.deviceId,
            name = device.name,
            addresses = runCatching { JsonInstant.decodeFromString<List<String>>(device.addresses) }.getOrDefault(listOf("dynamic")),
            paused = device.paused,
            online = engine.connected.keys.any { it.toString() == device.deviceId },
        )
    },
    pendingDevices = pendingDevices.map { (id, name) -> LanSyncPendingDeviceDto(id, name) },
    pendingFolders = pendingFolders.map { LanSyncPendingFolderDto(it.deviceId, it.deviceName, it.folderId, it.label) },
    sharedWorkspaceIds = folders.map { it.workspaceId },
)

private suspend fun workspaceDto(manager: LanSyncManager, ws: WorkspaceEntity): LanSyncWorkspaceDto {
    val state = manager.freshState()
    val folder: LanSyncFolderEntity? = state.folderFor(ws.id)
    val status = folder?.let { state.engine.folders[it.folderId] }
    return LanSyncWorkspaceDto(
        remote = ws.remoteEnabled,
        folder = folder?.let {
            LanSyncFolderDto(it.folderId, it.label, it.type, manager.devicesOf(it), it.paused, it.syncMode, it.syncIntervalMinutes, it.lastSyncedAt)
        },
        status = folder?.let {
            LanSyncFolderStatusDto(
                state = status?.state?.name?.lowercase() ?: "not_running",
                needFiles = status?.needFiles ?: 0,
                needBytes = status?.needBytes ?: 0,
                failed = status?.failed.orEmpty(),
                deferred = status?.deferred?.size ?: 0,
                error = status?.error,
                syncing = it.folderId in state.syncing,
                watchLimited = it.folderId in state.watchLimited,
            )
        },
        conflicts = if (folder == null) 0 else manager.conflicts(ws.id).size,
        supportsResolve = true,
    )
}
